package main

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"sort"
	"strings"
	"sync"
	"time"

	xraycore "github.com/xtls/xray-core/core"
	xnet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/infra/conf/serial"

	// Minimal Xray features required for outbound dialing (VLESS/Reality, Trojan, SS, VMess).
	_ "github.com/xtls/xray-core/app/dispatcher"
	_ "github.com/xtls/xray-core/app/log"
	_ "github.com/xtls/xray-core/app/policy"
	_ "github.com/xtls/xray-core/app/proxyman/inbound"
	_ "github.com/xtls/xray-core/app/proxyman/outbound"
	_ "github.com/xtls/xray-core/proxy/blackhole"
	_ "github.com/xtls/xray-core/proxy/freedom"
	_ "github.com/xtls/xray-core/proxy/shadowsocks"
	_ "github.com/xtls/xray-core/proxy/trojan"
	_ "github.com/xtls/xray-core/proxy/vless/outbound"
	_ "github.com/xtls/xray-core/proxy/vmess/outbound"
	_ "github.com/xtls/xray-core/transport/internet/grpc"
	_ "github.com/xtls/xray-core/transport/internet/httpupgrade"
	_ "github.com/xtls/xray-core/transport/internet/reality"
	_ "github.com/xtls/xray-core/transport/internet/splithttp"
	_ "github.com/xtls/xray-core/transport/internet/tcp"
	_ "github.com/xtls/xray-core/transport/internet/tls"
	_ "github.com/xtls/xray-core/transport/internet/udp"
	_ "github.com/xtls/xray-core/transport/internet/websocket"
	_ "github.com/xtls/xray-core/transport/internet/headers/http"
	_ "github.com/xtls/xray-core/transport/internet/headers/noop"
	_ "github.com/xtls/xray-core/transport/internet/tagged/taggedimpl"
)

// Verified public feeds mirrored via CDNs & direct raw mirrors reachable without VPN.
var defaultFeeds = []string{
	"https://cdn.jsdelivr.net/gh/igareck/vpn-configs-for-russia@main/BLACK_VLESS_RUS.txt",
	"https://fastly.jsdelivr.net/gh/igareck/vpn-configs-for-russia@main/BLACK_VLESS_RUS_mobile.txt",
	"https://cdn.jsdelivr.net/gh/igareck/vpn-configs-for-russia@main/Vless-Reality-White-Lists-Rus-Mobile.txt",
	"https://gitlab.com/igareck/vpn-configs-for-russia/-/raw/main/BLACK_VLESS_RUS.txt",
	"https://cdn.jsdelivr.net/gh/roosterkid/openproxylist@main/V2RAY_RAW.txt",
	"https://cdn.jsdelivr.net/gh/barry-far/V2ray-Config@main/Splitted-By-Protocol/vless.txt",
	"https://cdn.jsdelivr.net/gh/SoliSpirit/v2ray-configs@main/Protocols/vless.txt",
	"https://cdn.jsdelivr.net/gh/barry-far/V2ray-Config@main/Splitted-By-Protocol/trojan.txt",
	"https://cdn.jsdelivr.net/gh/SoliSpirit/v2ray-configs@main/Protocols/trojan.txt",
	"https://cdn.jsdelivr.net/gh/ebrasha/free-v2ray-public-list@main/vless_configs.txt",
	"https://cdn.jsdelivr.net/gh/Epodonios/v2ray-configs@main/Splitted-By-Protocol/vless.txt",
	"https://cdn.jsdelivr.net/gh/Epodonios/v2ray-configs@main/Splitted-By-Protocol/trojan.txt",
	"https://raw.githubusercontent.com/igareck/vpn-configs-for-russia/main/BLACK_VLESS_RUS.txt",
	"https://raw.githubusercontent.com/barry-far/V2ray-Config/main/Splitted-By-Protocol/vless.txt",
	"https://cdn.jsdelivr.net/gh/barry-far/V2ray-Config@main/Splitted-By-Protocol/vmess.txt",
	"https://cdn.jsdelivr.net/gh/barry-far/V2ray-Config@main/Splitted-By-Protocol/ss.txt",
	"https://cdn.jsdelivr.net/gh/SoliSpirit/v2ray-configs@main/Protocols/vmess.txt",
	"https://cdn.jsdelivr.net/gh/SoliSpirit/v2ray-configs@main/Protocols/shadowsocks.txt",
	"https://cdn.jsdelivr.net/gh/AvenCores/goida-vpn-configs@main/githubmirror/26.txt",
	"https://cdn.jsdelivr.net/gh/AvenCores/goida-vpn-configs@main/githubmirror/1.txt",
	"https://cdn.jsdelivr.net/gh/zieng2/wl@main/vless_universal.txt",
	"https://cdn.jsdelivr.net/gh/zieng2/wl@main/vless_lite.txt",
	"https://cdn.jsdelivr.net/gh/yebekhe/TVC@main/subscriptions/xray/normal/vless",
	"https://cdn.jsdelivr.net/gh/yebekhe/TVC@main/subscriptions/xray/normal/trojan",
	"https://cdn.jsdelivr.net/gh/MahsaNetConfigTopic/config@main/xray_final.txt",
	"https://fastly.jsdelivr.net/gh/barry-far/V2ray-Config@main/Splitted-By-Protocol/vless.txt",
	"https://fastly.jsdelivr.net/gh/SoliSpirit/v2ray-configs@main/Protocols/vless.txt",
	"https://cdn.jsdelivr.net/gh/NiREvil/vless@main/sub/SSTime",
	"https://cdn.jsdelivr.net/gh/MatinGhanbari/v2ray-configs@main/subscriptions/v2ray/super-sub.txt",
	"https://cdn.jsdelivr.net/gh/peasoft/NoMoreWalls@master/list_raw.txt",
}

// European regions prioritized for lower latency & faster AI streaming.
var preferredEUCountries = map[string]bool{
	"DE": true, "NL": true, "FI": true, "PL": true, "CH": true, "GB": true,
	"SE": true, "FR": true, "AT": true, "CZ": true, "NO": true, "DK": true, "IE": true,
}

func effectiveLatencyMs(n Node) int {
	if n.LatencyMs <= 0 {
		return 999999
	}
	ms := n.LatencyMs
	if preferredEUCountries[strings.ToUpper(strings.TrimSpace(n.Country))] {
		ms -= 250
		if ms < 1 {
			ms = 1
		}
	}
	return ms
}

func isSubscriptionURL(raw string) bool {
	u := strings.ToLower(strings.TrimSpace(raw))
	if !strings.HasPrefix(u, "http://") && !strings.HasPrefix(u, "https://") {
		return false
	}
	return !strings.Contains(u, "/tunnel")
}

func shouldSmartUpgrade(activeLatencyMs int, best Node, activeKey string, sinceTraffic time.Duration) bool {
	if sinceTraffic < 15*time.Second {
		return false
	}
	if activeLatencyMs < 1800 || best.LatencyMs <= 0 || best.Key() == activeKey {
		return false
	}
	return best.LatencyMs <= 1000 && best.LatencyMs*18 <= activeLatencyMs*10
}

func resolveNodeCountry(n Node, probedCountry string) string {
	c := strings.ToUpper(strings.TrimSpace(probedCountry))
	if c != "" {
		return c
	}
	if n.Country != "" {
		return strings.ToUpper(strings.TrimSpace(n.Country))
	}
	if hint := InferCountryFromName(n.Name); hint != "" && !restrictedCountries[hint] {
		return hint
	}
	return ""
}

type TunnelManager struct {
	mu        sync.RWMutex
	cachePath string
	relayURL  string
	weakWifi  bool

	mode           string // probing | direct | searching | relay | autopool
	ready          bool
	detail         string
	activeNode     *Node
	activeInst     *xraycore.Instance
	standbyNode    *Node
	standbyInst    *xraycore.Instance
	warmingStandby bool
	activeRelay    *RelayClient
	pool           []Node // top verified fastest nodes
	poolIdx        int
	country        string
	latencyMs      int
	latencySum     int64
	latencyCount   int64
	failovers      int
	hedgedWins     int64
	hotSwaps       int64
	primaryLosses  int
	lastProbe      time.Time
	lastTraffic    time.Time
	watchdogFails  int
	connectedSince time.Time
	lastDirectFail time.Time
	lastSlowHunt   time.Time
	reprobing      bool
	lastReprobe    time.Time
	nodeFails      map[string]int
	nodeOK         map[string]int
	searching      bool
}

func NewTunnelManager(cachePath, relayURL string) *TunnelManager {
	m := &TunnelManager{
		cachePath: cachePath,
		relayURL:  relayURL,
		weakWifi:  true,
		mode:      "probing",
		detail:    "проверка прямого доступа к Google AI…",
		nodeFails: make(map[string]int),
		nodeOK:    make(map[string]int),
	}
	m.loadCache()
	return m
}

func (m *TunnelManager) SetWeakWifi(on bool) {
	m.mu.Lock()
	m.weakWifi = on
	m.mu.Unlock()
}

func (m *TunnelManager) Status() map[string]any {
	m.mu.RLock()
	defer m.mu.RUnlock()
	activeName := ""
	if m.activeNode != nil {
		activeName = m.activeNode.DisplayName()
	}
	standbyName := ""
	standbyCountry := ""
	if m.standbyNode != nil && m.standbyInst != nil {
		standbyName = m.standbyNode.DisplayName()
		standbyCountry = m.standbyNode.Country
	}
	avgLatency := 0
	if m.latencyCount > 0 {
		avgLatency = int(m.latencySum / m.latencyCount)
	}
	return map[string]any{
		"mode":           m.mode,
		"ready":          m.ready,
		"detail":         m.detail,
		"activeNode":     activeName,
		"standbyNode":    standbyName,
		"standbyCountry": standbyCountry,
		"weakWifi":       m.weakWifi,
		"country":        m.country,
		"latencyMs":      m.latencyMs,
		"avgLatencyMs":   avgLatency,
		"failovers":      m.failovers,
		"hedgedWins":     m.hedgedWins,
		"hotSwaps":       m.hotSwaps,
		"poolSize":       len(m.pool),
		"uptimeSec": func() int64 {
			if m.ready && !m.connectedSince.IsZero() {
				return int64(time.Since(m.connectedSince).Seconds())
			}
			return 0
		}(),
	}
}

// Diag runs live end-to-end probes (Gemini + Cloud Code + GitHub + IP/Country)
// through the active tunnel/direct dialer for the Settings "Тест Google" button.
func (m *TunnelManager) Diag(ctx context.Context) map[string]any {
	dctx, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()

	var googleRes ProbeResult
	var ghOK bool
	var ghMs int
	var ghErr string

	var wg sync.WaitGroup
	wg.Add(2)
	go func() {
		defer wg.Done()
		googleRes = ProbeGoogleAI(dctx, m.Dial)
	}()
	go func() {
		defer wg.Done()
		ghOK, ghMs, ghErr = ProbeGitHub(dctx, m.Dial)
	}()
	wg.Wait()

	st := m.Status()
	st["googleOk"] = googleRes.OK
	st["googleMs"] = googleRes.LatencyMs
	st["googleError"] = googleRes.Error
	st["geoBlock"] = googleRes.GeoBlock
	st["egressIp"] = googleRes.IP
	if googleRes.Country != "" {
		st["egressCountry"] = googleRes.Country
	} else {
		st["egressCountry"] = st["country"]
	}
	st["githubOk"] = ghOK
	st["githubMs"] = ghMs
	st["githubError"] = ghErr
	return st
}

func (m *TunnelManager) Start(ctx context.Context) {
	m.Reprobe(ctx, false)
	go m.healthLoop(ctx)
}

func xrayDialFunc(inst *xraycore.Instance) DialFunc {
	return func(dctx context.Context, network, addr string) (net.Conn, error) {
		dest, err := xnet.ParseDestination("tcp:" + addr)
		if err != nil {
			return nil, err
		}
		return xraycore.Dial(dctx, inst, dest)
	}
}

// healthLoop uses an adaptive interval to save battery: checks every ~60s
// while traffic is active, and backs off to 3 min when idle. In Weak Wi-Fi
// mode it uses lightweight single-handshake keepalive probes and promotes the
// hot-standby tunnel in 0ms on primary failure.
func (m *TunnelManager) healthLoop(ctx context.Context) {
	timer := time.NewTimer(60 * time.Second)
	defer timer.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-timer.C:
		}
		m.mu.RLock()
		mode := m.mode
		ready := m.ready
		inst := m.activeInst
		standbyInst := m.standbyInst
		weakWifi := m.weakWifi
		searching := m.searching
		lastTraffic := m.lastTraffic
		m.mu.RUnlock()

		idle := !lastTraffic.IsZero() && time.Since(lastTraffic) > 2*time.Minute
		nextWait := 60 * time.Second
		if idle {
			nextWait = 180 * time.Second
		}
		timer.Reset(nextWait)

		if searching {
			continue
		}
		if !ready {
			log.Printf("[autotunnel] watchdog: tunnel not ready (mode=%s), re-probing…", mode)
			m.Reprobe(ctx, false)
			continue
		}
		if mode != "autopool" || inst == nil || idle {
			continue
		}

		timeout := 8 * time.Second
		if weakWifi {
			timeout = 10 * time.Second
		}
		tctx, cancel := context.WithTimeout(ctx, timeout)
		res := ProbeFastKeepAlive(tctx, xrayDialFunc(inst))
		cancel()

		if !res.OK {
			failLimit := 2
			if weakWifi {
				failLimit = 3
			}
			m.mu.Lock()
			m.watchdogFails++
			fails := m.watchdogFails
			hasStandby := m.standbyInst != nil && m.standbyNode != nil
			m.mu.Unlock()

			// Instant 0ms failover to hot-standby if we already have a warm backup
			if fails >= 2 && hasStandby {
				log.Printf("[autotunnel] watchdog: primary failed %d times (%s), hot-swapping to standby", fails, res.Error)
				if m.promoteStandby(ctx) {
					continue
				}
			}
			if fails >= failLimit {
				log.Printf("[autotunnel] watchdog: %d consecutive failures (%s), rotating…", fails, res.Error)
				m.mu.Lock()
				m.watchdogFails = 0
				m.failovers++
				if m.activeNode != nil {
					m.recordNodeFailLocked(m.activeNode.Key())
				}
				m.mu.Unlock()
				m.Rotate(ctx, true)
			} else {
				log.Printf("[autotunnel] watchdog: transient failure %d/%d (%s), keeping node", fails, failLimit, res.Error)
			}
		} else {
			var upgradeCand *Node
			m.mu.Lock()
			m.watchdogFails = 0
			m.primaryLosses = 0
			if m.latencyMs > 0 {
				// Exponential moving average smooths weak-Wi-Fi latency spikes
				m.latencyMs = (m.latencyMs*6 + res.LatencyMs*4) / 10
			} else {
				m.latencyMs = res.LatencyMs
			}
			m.latencySum += int64(res.LatencyMs)
			m.latencyCount++
			m.lastProbe = time.Now()
			if m.activeNode != nil {
				k := m.activeNode.Key()
				m.nodeOK[k]++
				delete(m.nodeFails, k)
			}
			needTopUp := len(m.pool) < 6 && !m.searching
			needStandby := m.weakWifi && standbyInst == nil && len(m.pool) >= 2 && !m.warmingStandby
			needSlowHunt := m.latencyMs >= 1800 && !m.searching &&
				(m.lastSlowHunt.IsZero() || time.Since(m.lastSlowHunt) >= 4*time.Minute)
			if needSlowHunt {
				m.lastSlowHunt = time.Now()
			}
			if len(m.pool) > 0 && m.activeNode != nil {
				sinceT := time.Minute
				if !m.lastTraffic.IsZero() {
					sinceT = time.Since(m.lastTraffic)
				}
				best := m.pool[0]
				if shouldSmartUpgrade(m.latencyMs, best, m.activeNode.Key(), sinceT) {
					c := best
					upgradeCand = &c
				}
			}
			m.mu.Unlock()
			if upgradeCand != nil {
				log.Printf("[autotunnel] smart speed upgrade: %dms -> %s (%dms)",
					res.LatencyMs, upgradeCand.DisplayName(), upgradeCand.LatencyMs)
				m.tryActivateNode(ctx, *upgradeCand)
			}
			if needStandby {
				go m.warmStandby(ctx)
			}
			if needTopUp {
				go m.topUpPool(ctx)
			} else if needSlowHunt {
				go m.huntFasterEUNodes(ctx)
			}
		}
	}
}

// Reprobe checks direct connectivity and falls back to personal relay or
// Auto-Pool. Protected by a singleflight + cooldown guard so rapid weak-Wi-Fi
// link-property storms never spawn parallel reprobes or tear down a healthy
// active tunnel unnecessarily.
func (m *TunnelManager) Reprobe(ctx context.Context, forceBypass bool) {
	m.mu.Lock()
	if m.reprobing {
		m.mu.Unlock()
		return
	}
	if !forceBypass && m.ready && !m.lastReprobe.IsZero() && time.Since(m.lastReprobe) < 20*time.Second {
		m.mu.Unlock()
		return
	}
	m.reprobing = true
	m.lastReprobe = time.Now()
	curMode := m.mode
	curReady := m.ready
	curInst := m.activeInst
	m.mu.Unlock()

	defer func() {
		m.mu.Lock()
		m.reprobing = false
		m.mu.Unlock()
	}()

	// If we already have an active autopool tunnel and this is a non-forced
	// network jitter event (e.g. weak Wi-Fi RSSI/link change), verify the
	// active tunnel first — if it is still healthy, keep it seamlessly!
	if !forceBypass && curMode == "autopool" && curReady && curInst != nil {
		kctx, kcancel := context.WithTimeout(ctx, 4500*time.Millisecond)
		kres := ProbeFastKeepAlive(kctx, xrayDialFunc(curInst))
		kcancel()
		if kres.OK {
			log.Printf("[autotunnel] reprobe skipped: active tunnel still healthy (%dms)", kres.LatencyMs)
			return
		}
	}

	if !forceBypass {
		m.mu.RLock()
		recentFail := !m.lastDirectFail.IsZero() && time.Since(m.lastDirectFail) < 20*time.Second
		m.mu.RUnlock()
		if !recentFail {
			m.setState("probing", false, "проверка прямого доступа к Google AI…")
			res := ProbeGoogleAI(ctx, directDial)
			if res.OK {
				m.mu.Lock()
				m.closeActiveLocked()
				m.closeStandbyLocked()
				m.mode = "direct"
				m.ready = true
				m.country = res.Country
				m.latencyMs = res.LatencyMs
				m.detail = "работает напрямую"
				m.lastProbe = time.Now()
				m.connectedSince = time.Now()
				m.mu.Unlock()
				log.Printf("[autotunnel] direct access OK (country=%s, %dms)", res.Country, res.LatencyMs)
				return
			}
			m.mu.Lock()
			m.lastDirectFail = time.Now()
			m.mu.Unlock()
			log.Printf("[autotunnel] direct access blocked/failed: %s (geo=%v)", res.Error, res.GeoBlock)
		}
	}

	// Priority 2: personal key (vless://, trojan://, ss://, vmess://), subscription URL, or WSS relay
	if m.relayURL != "" {
		if node, err := ParseNodeURI(m.relayURL); err == nil {
			m.setState("searching", false, "подключение к личному серверу…")
			if m.tryActivateNode(ctx, node) {
				return
			}
			log.Printf("[autotunnel] personal node %s failed", node.Host)
		} else if isSubscriptionURL(m.relayURL) {
			m.setState("searching", false, "загрузка личной подписки…")
			subNodes := fetchCandidates(ctx, []string{m.relayURL}, 30)
			for i := 0; i < len(subNodes) && i < 10; i++ {
				if m.tryActivateNode(ctx, subNodes[i]) {
					log.Printf("[autotunnel] personal subscription node activated: %s", subNodes[i].Host)
					return
				}
			}
			log.Printf("[autotunnel] personal subscription had no reachable nodes (%d fetched)", len(subNodes))
		} else if rc, err := ParseRelayURL(m.relayURL); err == nil {
			m.setState("searching", false, "подключение к релею…")
			res := ProbeGoogleAI(ctx, rc.Dial)
			if res.OK {
				m.mu.Lock()
				m.closeActiveLocked()
				m.closeStandbyLocked()
				m.activeRelay = rc
				m.mode = "relay"
				m.ready = true
				m.country = res.Country
				m.latencyMs = res.LatencyMs
				m.detail = "релей активен"
				m.lastProbe = time.Now()
				m.connectedSince = time.Now()
				m.mu.Unlock()
				log.Printf("[autotunnel] relay OK (%s, %dms)", res.Country, res.LatencyMs)
				return
			}
			log.Printf("[autotunnel] relay failed: %s", res.Error)
		}
	}

	// Priority 3: built-in Auto-Pool (cached top nodes first, then live feeds)
	if m.activateFromCache(ctx) {
		return
	}
	m.refreshAndActivate(ctx)
}

// HandleTransportFail responds to an upstream transport error reported by
// ConnectRelay/UnlockProxy: promotes the hot-standby tunnel in 0ms if ready,
// otherwise falls back to Rotate.
func (m *TunnelManager) HandleTransportFail(ctx context.Context) {
	m.mu.RLock()
	hasStandby := m.standbyInst != nil && m.standbyNode != nil && m.mode == "autopool"
	m.mu.RUnlock()
	if hasStandby && m.promoteStandby(ctx) {
		return
	}
	m.Rotate(ctx, false)
}

// promoteStandby performs an instant 0ms hot-swap from standbyInst -> activeInst.
func (m *TunnelManager) promoteStandby(ctx context.Context) bool {
	m.mu.Lock()
	if m.standbyInst == nil || m.standbyNode == nil {
		m.mu.Unlock()
		return false
	}
	if m.activeNode != nil {
		m.recordNodeFailLocked(m.activeNode.Key())
	}
	oldInst := m.activeInst
	m.activeInst = m.standbyInst
	promoted := *m.standbyNode
	m.activeNode = &promoted
	m.standbyInst = nil
	m.standbyNode = nil
	m.mode = "autopool"
	m.ready = true
	m.country = promoted.Country
	m.latencyMs = promoted.LatencyMs
	m.detail = fmt.Sprintf("авто-обход: %s (%d мс)", promoted.DisplayName(), promoted.LatencyMs)
	m.watchdogFails = 0
	m.primaryLosses = 0
	m.failovers++
	m.hotSwaps++
	m.connectedSince = time.Now()
	m.syncPoolIdxLocked()
	m.mu.Unlock()

	if oldInst != nil {
		_ = oldInst.Close()
	}
	log.Printf("[autotunnel] instant 0ms hot-swap -> %s (%s, %dms)", promoted.Host, promoted.Country, promoted.LatencyMs)
	go m.warmStandby(ctx)
	return true
}

// warmStandby keeps a second live Xray outbound warm in memory (different host
// from activeNode) so Dial() can hedge on weak Wi-Fi stalls and fail over in 0ms.
func (m *TunnelManager) warmStandby(ctx context.Context) {
	m.mu.Lock()
	if !m.weakWifi || m.warmingStandby || m.mode != "autopool" || m.activeNode == nil || len(m.pool) < 2 {
		m.mu.Unlock()
		return
	}
	if m.standbyInst != nil && m.standbyNode != nil && m.standbyNode.Key() != m.activeNode.Key() {
		m.mu.Unlock()
		return
	}
	m.warmingStandby = true
	activeHost := strings.ToLower(m.activeNode.Host)
	activeKey := m.activeNode.Key()
	activeCountry := m.activeNode.Country
	var candidates []Node
	// Prefer a different host & different country first for route diversity
	for _, n := range m.pool {
		if n.Key() != activeKey && strings.ToLower(n.Host) != activeHost && n.Country != activeCountry {
			candidates = append(candidates, n)
		}
	}
	for _, n := range m.pool {
		if n.Key() != activeKey && strings.ToLower(n.Host) != activeHost && n.Country == activeCountry {
			candidates = append(candidates, n)
		}
	}
	m.mu.Unlock()

	defer func() {
		m.mu.Lock()
		m.warmingStandby = false
		m.mu.Unlock()
	}()

	for i := 0; i < len(candidates) && i < 3; i++ {
		cand := candidates[i]
		inst, err := buildXrayInstance(cand)
		if err != nil {
			continue
		}
		if err := inst.Start(); err != nil {
			_ = inst.Close()
			continue
		}
		tctx, cancel := context.WithTimeout(ctx, 8*time.Second)
		res := ProbeFastKeepAlive(tctx, xrayDialFunc(inst))
		cancel()
		if !res.OK {
			_ = inst.Close()
			continue
		}
		cand.Country = resolveNodeCountry(cand, res.Country)
		cand.LatencyMs = res.LatencyMs
		cand.LastOKUnix = time.Now().Unix()

		m.mu.Lock()
		if m.mode != "autopool" || m.activeNode == nil || m.activeNode.Key() == cand.Key() {
			m.mu.Unlock()
			_ = inst.Close()
			return
		}
		m.closeStandbyLocked()
		m.standbyInst = inst
		cCopy := cand
		m.standbyNode = &cCopy
		m.mu.Unlock()
		log.Printf("[autotunnel] hot-standby ready: %s (%s, %dms)", cand.Host, cand.Country, cand.LatencyMs)
		return
	}
}

func (m *TunnelManager) Rotate(ctx context.Context, forceBypass bool) bool {
	m.mu.Lock()
	if len(m.pool) > 1 {
		m.poolIdx = (m.poolIdx + 1) % len(m.pool)
		cand := m.pool[m.poolIdx]
		m.mu.Unlock()
		if m.tryActivateNode(ctx, cand) {
			return true
		}
	} else {
		m.mu.Unlock()
	}
	if forceBypass {
		return m.refreshAndActivate(ctx)
	}
	m.Reprobe(ctx, false)
	m.mu.RLock()
	ok := m.ready
	m.mu.RUnlock()
	return ok
}

// Nodes returns the current pool snapshot for manual selection in the UI.
// Matches active and standby by node Key() so pool re-sorting can never desync
// the highlighted server.
func (m *TunnelManager) Nodes() []map[string]any {
	m.mu.RLock()
	defer m.mu.RUnlock()
	activeKey := ""
	if m.activeNode != nil && m.mode == "autopool" {
		activeKey = m.activeNode.Key()
	}
	standbyKey := ""
	if m.standbyNode != nil && m.standbyInst != nil && m.mode == "autopool" {
		standbyKey = m.standbyNode.Key()
	}
	out := make([]map[string]any, 0, len(m.pool))
	for i, n := range m.pool {
		c := resolveNodeCountry(n, "")
		n.Country = c
		out = append(out, map[string]any{
			"index":     i,
			"name":      n.DisplayName(),
			"country":   c,
			"eu":        preferredEUCountries[c],
			"latencyMs": n.LatencyMs,
			"active":    activeKey != "" && n.Key() == activeKey,
			"standby":   standbyKey != "" && n.Key() == standbyKey,
		})
	}
	return out
}

// SelectNode switches immediately to pool[idx] if healthy and pins it to index 0.
func (m *TunnelManager) SelectNode(ctx context.Context, idx int) bool {
	m.mu.RLock()
	if idx < 0 || idx >= len(m.pool) {
		m.mu.RUnlock()
		return false
	}
	cand := m.pool[idx]
	m.mu.RUnlock()
	if m.tryActivateNode(ctx, cand) {
		m.mu.Lock()
		for i := range m.pool {
			if m.pool[i].Key() == cand.Key() {
				if i > 0 {
					pinned := m.pool[i]
					copy(m.pool[1:i+1], m.pool[0:i])
					m.pool[0] = pinned
				}
				m.poolIdx = 0
				break
			}
		}
		m.watchdogFails = 0
		m.saveCacheLocked()
		m.mu.Unlock()
		return true
	}
	return false
}

// recordNodeFailLocked increments a node's failure streak and prunes it after 3 consecutive fails.
func (m *TunnelManager) recordNodeFailLocked(key string) bool {
	if key == "" {
		return false
	}
	if m.nodeFails == nil {
		m.nodeFails = make(map[string]int)
	}
	m.nodeFails[key]++
	if m.nodeFails[key] < 3 {
		return false
	}
	delete(m.nodeFails, key)
	pruned := false
	for i := range m.pool {
		if m.pool[i].Key() == key {
			m.pool = append(m.pool[:i], m.pool[i+1:]...)
			m.syncPoolIdxLocked()
			pruned = true
			break
		}
	}
	if pruned {
		m.saveCacheLocked()
		log.Printf("[autotunnel] pruned dead node %s (poolSize=%d)", key, len(m.pool))
	}
	return pruned
}

func (m *TunnelManager) effectiveScoreMsLocked(n Node) int {
	ms := effectiveLatencyMs(n)
	if fails := m.nodeFails[n.Key()]; fails > 0 {
		ms += fails * 350
	}
	if okCnt := m.nodeOK[n.Key()]; okCnt > 0 {
		bonus := okCnt * 30
		if bonus > 150 {
			bonus = 150
		}
		ms -= bonus
		if ms < 1 {
			ms = 1
		}
	}
	return ms
}

func (m *TunnelManager) syncPoolIdxLocked() {
	if m.activeNode != nil {
		ak := m.activeNode.Key()
		for i := range m.pool {
			if m.pool[i].Key() == ak {
				m.poolIdx = i
				return
			}
		}
	}
	if m.poolIdx >= len(m.pool) {
		m.poolIdx = 0
	}
}

func (m *TunnelManager) sortPoolLocked() {
	sort.Slice(m.pool, func(i, j int) bool {
		return m.effectiveScoreMsLocked(m.pool[i]) < m.effectiveScoreMsLocked(m.pool[j])
	})
	m.syncPoolIdxLocked()
}

// topUpPool silently searches for backup servers when poolSize < 6 without
// disrupting the active tunnel.
func (m *TunnelManager) topUpPool(ctx context.Context) {
	m.mu.Lock()
	if m.searching || len(m.pool) >= 6 {
		m.mu.Unlock()
		return
	}
	m.searching = true
	existing := make(map[string]bool, len(m.pool))
	for _, n := range m.pool {
		existing[n.Key()] = true
	}
	m.mu.Unlock()
	defer func() {
		m.mu.Lock()
		m.searching = false
		m.mu.Unlock()
	}()

	candidates := fetchCandidates(ctx, defaultFeeds, 200)
	if len(candidates) == 0 {
		return
	}
	sort.Slice(candidates, func(i, j int) bool {
		return candidates[i].Score() > candidates[j].Score()
	})
	if len(candidates) > 65 {
		candidates = candidates[:65]
	}

	probeCtx, cancel := context.WithTimeout(ctx, 25*time.Second)
	defer cancel()
	results := make(chan Node, 8)
	var wg sync.WaitGroup
	sem := make(chan struct{}, 8)

	for _, c := range candidates {
		if existing[c.Key()] {
			continue
		}
		wg.Add(1)
		go func(n Node) {
			defer wg.Done()
			select {
			case sem <- struct{}{}:
			case <-probeCtx.Done():
				return
			}
			defer func() { <-sem }()
			tcpConn, tcpErr := (&net.Dialer{Timeout: 2000 * time.Millisecond}).DialContext(
				probeCtx, "tcp4", net.JoinHostPort(n.Host, fmt.Sprintf("%d", n.Port)))
			if tcpErr != nil {
				return
			}
			_ = tcpConn.Close()
			inst, err := buildXrayInstance(n)
			if err != nil {
				return
			}
			if err := inst.Start(); err != nil {
				_ = inst.Close()
				return
			}
			tctx, tcancel := context.WithTimeout(probeCtx, 7*time.Second)
			r := ProbeGoogleAI(tctx, xrayDialFunc(inst))
			tcancel()
			_ = inst.Close()
			if r.OK {
				n.Country = resolveNodeCountry(n, r.Country)
				n.LatencyMs = r.LatencyMs
				n.LastOKUnix = time.Now().Unix()
				select {
				case results <- n:
				default:
				}
			}
		}(c)
	}
	go func() {
		wg.Wait()
		close(results)
	}()

	var added []Node
	for n := range results {
		added = append(added, n)
		if len(added) >= 6 {
			cancel()
			break
		}
	}
	if len(added) == 0 {
		return
	}
	m.mu.Lock()
	for _, n := range added {
		if !existing[n.Key()] && len(m.pool) < 20 && (n.LatencyMs <= 3500 || len(m.pool) < 4) {
			existing[n.Key()] = true
			m.pool = append(m.pool, n)
		}
	}
	m.sortPoolLocked()
	m.saveCacheLocked()
	needStandby := m.weakWifi && m.standbyInst == nil
	m.mu.Unlock()
	log.Printf("[autotunnel] background top-up added %d backup node(s) (poolSize=%d)", len(added), len(m.pool))
	if needStandby {
		go m.warmStandby(ctx)
	}
}

// huntFasterEUNodes actively scans fresh feed candidates when the current active
// server is slow (>= 1800ms) so Smart Speed Upgrade can move to a fast EU node.
func (m *TunnelManager) huntFasterEUNodes(ctx context.Context) {
	m.mu.Lock()
	if m.searching {
		m.mu.Unlock()
		return
	}
	m.searching = true
	existing := make(map[string]bool, len(m.pool))
	for _, n := range m.pool {
		existing[n.Key()] = true
	}
	m.mu.Unlock()
	defer func() {
		m.mu.Lock()
		m.searching = false
		m.mu.Unlock()
	}()

	candidates := fetchCandidates(ctx, defaultFeeds, 180)
	if len(candidates) == 0 {
		return
	}
	sort.Slice(candidates, func(i, j int) bool {
		return candidates[i].Score() > candidates[j].Score()
	})
	if len(candidates) > 50 {
		candidates = candidates[:50]
	}

	probeCtx, cancel := context.WithTimeout(ctx, 20*time.Second)
	defer cancel()
	results := make(chan Node, 6)
	var wg sync.WaitGroup
	sem := make(chan struct{}, 8)

	for _, c := range candidates {
		if existing[c.Key()] {
			continue
		}
		wg.Add(1)
		go func(n Node) {
			defer wg.Done()
			select {
			case sem <- struct{}{}:
			case <-probeCtx.Done():
				return
			}
			defer func() { <-sem }()
			tcpConn, tcpErr := (&net.Dialer{Timeout: 1800 * time.Millisecond}).DialContext(
				probeCtx, "tcp4", net.JoinHostPort(n.Host, fmt.Sprintf("%d", n.Port)))
			if tcpErr != nil {
				return
			}
			_ = tcpConn.Close()
			inst, err := buildXrayInstance(n)
			if err != nil {
				return
			}
			if err := inst.Start(); err != nil {
				_ = inst.Close()
				return
			}
			tctx, tcancel := context.WithTimeout(probeCtx, 5*time.Second)
			r := ProbeGoogleAI(tctx, xrayDialFunc(inst))
			tcancel()
			_ = inst.Close()
			if r.OK && r.LatencyMs > 0 && r.LatencyMs <= 1200 {
				n.Country = resolveNodeCountry(n, r.Country)
				n.LatencyMs = r.LatencyMs
				n.LastOKUnix = time.Now().Unix()
				select {
				case results <- n:
				default:
				}
			}
		}(c)
	}
	go func() {
		wg.Wait()
		close(results)
	}()

	var found []Node
	for n := range results {
		found = append(found, n)
		if len(found) >= 4 {
			cancel()
			break
		}
	}
	if len(found) == 0 {
		return
	}
	m.mu.Lock()
	for _, n := range found {
		if !existing[n.Key()] {
			existing[n.Key()] = true
			m.pool = append(m.pool, n)
		}
	}
	m.sortPoolLocked()
	if len(m.pool) > 20 {
		m.pool = m.pool[:20]
		m.syncPoolIdxLocked()
	}
	m.saveCacheLocked()
	m.mu.Unlock()
	log.Printf("[autotunnel] fast EU hunt added %d fast node(s) (best=%dms)", len(found), found[0].LatencyMs)
}

// Dial connects to addr through the active relay, autopool, or direct dialer.
// In Weak Wi-Fi mode with a warm standbyInst, Dial uses Hedged Racing Dial:
// if primary fails or stalls > 2.2s on packet loss, standbyInst races in
// parallel and the first connection wins with zero 502 errors.
func (m *TunnelManager) Dial(ctx context.Context, network, addr string) (net.Conn, error) {
	m.mu.Lock()
	m.lastTraffic = time.Now()
	rc := m.activeRelay
	inst := m.activeInst
	standby := m.standbyInst
	weakWifi := m.weakWifi
	mode := m.mode
	m.mu.Unlock()

	if mode == "relay" && rc != nil {
		return rc.Dial(ctx, network, addr)
	}
	if mode == "autopool" && inst != nil {
		dest, err := xnet.ParseDestination("tcp:" + addr)
		if err != nil {
			return nil, err
		}
		if !weakWifi || standby == nil {
			return xraycore.Dial(ctx, inst, dest)
		}
		return m.hedgedDial(ctx, inst, standby, dest)
	}
	return directDial(ctx, network, addr)
}

func (m *TunnelManager) hedgedDial(ctx context.Context, primary, standby *xraycore.Instance, dest xnet.Destination) (net.Conn, error) {
	type dialRes struct {
		conn    net.Conn
		err     error
		standby bool
	}
	ch := make(chan dialRes, 2)

	// Start primary dial immediately
	go func() {
		c, err := xraycore.Dial(ctx, primary, dest)
		ch <- dialRes{conn: c, err: err, standby: false}
	}()

	// Wait up to 2200ms for primary before hedging on standby
	hedgeTimer := time.NewTimer(2200 * time.Millisecond)
	defer hedgeTimer.Stop()

	standbyLaunched := false
	launchStandby := func() {
		if standbyLaunched {
			return
		}
		standbyLaunched = true
		go func() {
			c, err := xraycore.Dial(ctx, standby, dest)
			ch <- dialRes{conn: c, err: err, standby: true}
		}()
	}

	var firstErr error
	pending := 1

	select {
	case <-ctx.Done():
		return nil, ctx.Err()
	case r := <-ch:
		pending--
		if r.err == nil {
			m.mu.Lock()
			m.primaryLosses = 0
			m.mu.Unlock()
			return r.conn, nil
		}
		firstErr = r.err
		// Primary failed immediately — try standby right away!
		launchStandby()
		pending++
	case <-hedgeTimer.C:
		// Primary stalled > 2.2s (weak Wi-Fi packet loss) — race standby in parallel!
		launchStandby()
		pending++
	}

	for pending > 0 {
		select {
		case <-ctx.Done():
			return nil, ctx.Err()
		case r := <-ch:
			pending--
			if r.err == nil {
				// Drain and close the slower loser in background so no socket leaks
				if pending > 0 {
					go func() {
						if late, ok := <-ch; ok && late.conn != nil {
							_ = late.conn.Close()
						}
					}()
				}
				if r.standby {
					shouldPromote := false
					m.mu.Lock()
					m.hedgedWins++
					m.primaryLosses++
					if m.primaryLosses >= 3 || (firstErr != nil && m.primaryLosses >= 2) {
						shouldPromote = true
					}
					m.mu.Unlock()
					if shouldPromote {
						go m.promoteStandby(context.Background())
					}
				} else {
					m.mu.Lock()
					m.primaryLosses = 0
					m.mu.Unlock()
				}
				return r.conn, nil
			}
			firstErr = r.err
		}
	}
	return nil, firstErr
}

func (m *TunnelManager) setState(mode string, ready bool, detail string) {
	m.mu.Lock()
	m.mode = mode
	m.ready = ready
	m.detail = detail
	m.mu.Unlock()
}

func (m *TunnelManager) closeActiveLocked() {
	if m.activeInst != nil {
		_ = m.activeInst.Close()
		m.activeInst = nil
	}
	m.activeRelay = nil
	m.activeNode = nil
}

func (m *TunnelManager) closeStandbyLocked() {
	if m.standbyInst != nil {
		_ = m.standbyInst.Close()
		m.standbyInst = nil
	}
	m.standbyNode = nil
}

func (m *TunnelManager) loadCache() {
	if m.cachePath == "" {
		return
	}
	b, err := os.ReadFile(m.cachePath)
	if err != nil {
		return
	}
	var cached []Node
	if err := json.Unmarshal(b, &cached); err == nil && len(cached) > 0 {
		m.pool = cached
	}
}

func (m *TunnelManager) saveCacheLocked() {
	if m.cachePath == "" {
		return
	}
	b, err := json.MarshalIndent(m.pool, "", "  ")
	if err == nil {
		_ = os.WriteFile(m.cachePath, b, 0600)
	}
}

// activateFromCache probes up to the top 3 cached nodes in parallel (Happy Eyeballs)
// and activates the fastest responder first, falling back sequentially to the rest.
func (m *TunnelManager) activateFromCache(ctx context.Context) bool {
	m.mu.RLock()
	snapshot := append([]Node(nil), m.pool...)
	m.mu.RUnlock()
	if len(snapshot) == 0 {
		return false
	}
	m.setState("searching", false, "быстрый старт из кэша…")
	topN := len(snapshot)
	if topN > 3 {
		topN = 3
	}
	type probeWin struct {
		idx int
		n   Node
	}
	ch := make(chan probeWin, topN)
	pctx, cancel := context.WithTimeout(ctx, 8*time.Second)
	defer cancel()
	var wg sync.WaitGroup
	for i := 0; i < topN; i++ {
		wg.Add(1)
		go func(idx int, cand Node) {
			defer wg.Done()
			inst, err := buildXrayInstance(cand)
			if err != nil {
				return
			}
			if err := inst.Start(); err != nil {
				_ = inst.Close()
				return
			}
			res := ProbeGoogleAI(pctx, xrayDialFunc(inst))
			_ = inst.Close()
			if res.OK {
				cand.Country = resolveNodeCountry(cand, res.Country)
				cand.LatencyMs = res.LatencyMs
				select {
				case ch <- probeWin{idx: idx, n: cand}:
				default:
				}
			}
		}(i, snapshot[i])
	}
	go func() {
		wg.Wait()
		close(ch)
	}()
	for win := range ch {
		cancel()
		if m.tryActivateNode(ctx, win.n) {
			return true
		}
	}
	for i := topN; i < len(snapshot); i++ {
		if m.tryActivateNode(ctx, snapshot[i]) {
			return true
		}
	}
	return false
}

func (m *TunnelManager) tryActivateNode(ctx context.Context, n Node) bool {
	inst, err := buildXrayInstance(n)
	if err != nil {
		return false
	}
	if err := inst.Start(); err != nil {
		_ = inst.Close()
		return false
	}
	tctx, cancel := context.WithTimeout(ctx, 9*time.Second)
	res := ProbeGoogleAI(tctx, xrayDialFunc(inst))
	cancel()
	if !res.OK {
		_ = inst.Close()
		return false
	}
	n.Country = resolveNodeCountry(n, res.Country)
	n.LatencyMs = res.LatencyMs
	n.LastOKUnix = time.Now().Unix()

	m.mu.Lock()
	m.closeActiveLocked()
	m.activeInst = inst
	nCopy := n
	m.activeNode = &nCopy
	// If standby happened to be the same node we just activated, clear it so a fresh backup warms up
	if m.standbyNode != nil && m.standbyNode.Key() == n.Key() {
		m.closeStandbyLocked()
	}
	for i := range m.pool {
		if m.pool[i].Key() == n.Key() {
			m.pool[i].Country = n.Country
			m.pool[i].LatencyMs = res.LatencyMs
			m.pool[i].LastOKUnix = n.LastOKUnix
			m.poolIdx = i
			m.saveCacheLocked()
			break
		}
	}
	m.mode = "autopool"
	m.ready = true
	m.country = n.Country
	m.latencyMs = res.LatencyMs
	m.latencySum += int64(res.LatencyMs)
	m.latencyCount++
	m.detail = fmt.Sprintf("авто-обход: %s (%d мс)", n.DisplayName(), res.LatencyMs)
	m.lastProbe = time.Now()
	m.connectedSince = time.Now()
	m.primaryLosses = 0
	m.watchdogFails = 0
	m.nodeOK[n.Key()]++
	needStandby := m.weakWifi && m.standbyInst == nil && len(m.pool) >= 2
	m.mu.Unlock()
	log.Printf("[autotunnel] activated node %s (%s, %dms)", n.Host, n.Country, res.LatencyMs)
	if needStandby {
		go m.warmStandby(ctx)
	}
	return true
}

func (m *TunnelManager) refreshAndActivate(ctx context.Context) bool {
	m.mu.Lock()
	if m.searching {
		m.mu.Unlock()
		return false
	}
	m.searching = true
	m.mode = "searching"
	m.ready = false
	m.detail = "поиск живого зарубежного узла…"
	m.mu.Unlock()
	defer func() {
		m.mu.Lock()
		m.searching = false
		m.mu.Unlock()
	}()

	candidates := fetchCandidates(ctx, defaultFeeds, 320)
	if len(candidates) == 0 {
		m.setState("searching", false, "не удалось загрузить список узлов")
		return false
	}
	sort.Slice(candidates, func(i, j int) bool {
		return candidates[i].Score() > candidates[j].Score()
	})
	if len(candidates) > 120 {
		candidates = candidates[:120]
	}

	type result struct {
		node Node
		res  ProbeResult
	}
	results := make(chan result, 16)
	var wg sync.WaitGroup
	sem := make(chan struct{}, 16)

	probeCtx, cancel := context.WithTimeout(ctx, 35*time.Second)
	defer cancel()

	for _, c := range candidates {
		wg.Add(1)
		go func(n Node) {
			defer wg.Done()
			select {
			case sem <- struct{}{}:
			case <-probeCtx.Done():
				return
			}
			defer func() { <-sem }()

			// Fast IPv4 TCP pre-check (1.8s) skips dead nodes before spinning up Xray/TLS.
			tcpConn, tcpErr := (&net.Dialer{Timeout: 1800 * time.Millisecond}).DialContext(
				probeCtx, "tcp4", net.JoinHostPort(n.Host, fmt.Sprintf("%d", n.Port)))
			if tcpErr != nil {
				return
			}
			_ = tcpConn.Close()

			inst, err := buildXrayInstance(n)
			if err != nil {
				return
			}
			if err := inst.Start(); err != nil {
				_ = inst.Close()
				return
			}
			tctx, tcancel := context.WithTimeout(probeCtx, 8*time.Second)
			r := ProbeGoogleAI(tctx, xrayDialFunc(inst))
			tcancel()
			_ = inst.Close()
			if r.OK {
				n.Country = resolveNodeCountry(n, r.Country)
				n.LatencyMs = r.LatencyMs
				n.LastOKUnix = time.Now().Unix()
				select {
				case results <- result{node: n, res: r}:
				default:
				}
			}
		}(c)
	}

	go func() {
		wg.Wait()
		close(results)
	}()

	var winners []Node
	fastCount := 0
	var graceTimer *time.Timer
	defer func() {
		if graceTimer != nil {
			graceTimer.Stop()
		}
	}()

	for r := range results {
		winners = append(winners, r.node)
		if len(winners) == 1 {
			graceTimer = time.AfterFunc(5*time.Second, cancel)
		}
		if r.node.LatencyMs > 0 && r.node.LatencyMs <= 1500 {
			fastCount++
		}
		if fastCount >= 5 || len(winners) >= 12 {
			cancel()
			break
		}
	}
	if len(winners) == 0 {
		m.setState("searching", false, "живые узлы не найдены — проверьте интернет")
		return false
	}
	sort.Slice(winners, func(i, j int) bool {
		return effectiveLatencyMs(winners[i]) < effectiveLatencyMs(winners[j])
	})
	m.mu.Lock()
	m.pool = winners
	m.poolIdx = 0
	m.saveCacheLocked()
	m.mu.Unlock()

	for i, w := range winners {
		if m.tryActivateNode(ctx, w) {
			m.mu.Lock()
			m.poolIdx = i
			m.mu.Unlock()
			return true
		}
	}
	m.setState("searching", false, "не удалось активировать найденные узлы")
	return false
}

func buildXrayInstance(n Node) (*xraycore.Instance, error) {
	rawJSON, err := BuildXrayJSON(n)
	if err != nil {
		return nil, err
	}
	cfg, err := serial.LoadJSONConfig(bytes.NewReader(rawJSON))
	if err != nil {
		return nil, err
	}
	return xraycore.New(cfg)
}

func fetchCandidates(ctx context.Context, feeds []string, limit int) []Node {
	tr := &http.Transport{
		DialContext:       directDial,
		DisableKeepAlives: true,
	}
	defer tr.CloseIdleConnections()
	client := &http.Client{
		Timeout:   5 * time.Second,
		Transport: tr,
	}
	type feedOut struct {
		nodes []Node
	}
	ch := make(chan feedOut, len(feeds))
	var wg sync.WaitGroup
	fctx, cancel := context.WithTimeout(ctx, 7*time.Second)
	defer cancel()

	for _, u := range feeds {
		wg.Add(1)
		go func(feedURL string) {
			defer wg.Done()
			req, err := http.NewRequestWithContext(fctx, http.MethodGet, feedURL, nil)
			if err != nil {
				return
			}
			resp, err := client.Do(req)
			if err != nil {
				return
			}
			body, _ := io.ReadAll(io.LimitReader(resp.Body, 2<<20))
			_ = resp.Body.Close()
			if resp.StatusCode != 200 {
				return
			}
			ch <- feedOut{nodes: ParseFeedLines(body)}
		}(u)
	}
	go func() {
		wg.Wait()
		close(ch)
	}()

	var out []Node
	seen := map[string]bool{}
	for item := range ch {
		for _, n := range item.nodes {
			k := n.Key()
			if seen[k] {
				continue
			}
			seen[k] = true
			out = append(out, n)
			if len(out) >= limit {
				return out
			}
		}
	}
	return out
}
