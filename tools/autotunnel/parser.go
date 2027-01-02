package main

import (
	"encoding/base64"
	"encoding/json"
	"fmt"
	"net"
	"net/url"
	"strconv"
	"strings"
)

// Node is a normalized proxy/tunnel endpoint parsed from vless://, trojan://,
// ss://, or vmess:// URIs.
type Node struct {
	URI        string `json:"uri"`
	Protocol   string `json:"protocol"` // vless | trojan | shadowsocks | vmess
	Host       string `json:"host"`
	Port       int    `json:"port"`
	ID         string `json:"id"`       // UUID or password
	Method     string `json:"method"`   // shadowsocks cipher or vmess security
	Flow       string `json:"flow"`     // e.g. xtls-rprx-vision
	Network    string `json:"network"`  // tcp | ws | grpc | httpupgrade | xhttp
	Security   string `json:"security"` // none | tls | reality
	SNI        string `json:"sni"`
	FP         string `json:"fp"`
	PBK        string `json:"pbk"`
	SID        string `json:"sid"`
	SPX        string `json:"spx"`
	Path       string `json:"path"`
	WSHeader   string `json:"wsHost"`
	Service    string `json:"service"`
	ALPN       string `json:"alpn"`
	Name       string `json:"name"`
	Country    string `json:"country,omitempty"`
	LatencyMs  int    `json:"latencyMs,omitempty"`
	LastOKUnix int64  `json:"lastOkUnix,omitempty"`
}

func (n Node) Key() string {
	return fmt.Sprintf("%s://%s:%d/%s/%s", n.Protocol, strings.ToLower(n.Host), n.Port, n.Security, n.Network)
}

func (n Node) DisplayName() string {
	if n.Country != "" {
		return fmt.Sprintf("%s (%s)", n.Country, n.Protocol)
	}
	if n.Name != "" {
		name := n.Name
		if len(name) > 28 {
			name = name[:28]
		}
		return name
	}
	return fmt.Sprintf("%s:%d", n.Host, n.Port)
}

// InferCountryFromName extracts a best-effort ISO-2 country code from flag
// emojis or country names inside a node remark. Used as a fallback when
// Cloudflare trace times out on weak Wi-Fi so the server list stays readable.
func InferCountryFromName(name string) string {
	if strings.TrimSpace(name) == "" {
		return ""
	}
	flagMap := []struct {
		token string
		code  string
	}{
		{"🇩🇪", "DE"}, {"🇳🇱", "NL"}, {"🇫🇮", "FI"}, {"🇵🇱", "PL"},
		{"🇨🇭", "CH"}, {"🇬🇧", "GB"}, {"🇸🇪", "SE"}, {"🇫🇷", "FR"},
		{"🇦🇹", "AT"}, {"🇨🇿", "CZ"}, {"🇳🇴", "NO"}, {"🇩🇰", "DK"},
		{"🇮🇪", "IE"}, {"🇪🇸", "ES"}, {"🇮🇹", "IT"}, {"🇱🇹", "LT"},
		{"🇱🇻", "LV"}, {"🇪🇪", "EE"}, {"🇷🇴", "RO"}, {"🇧🇬", "BG"},
		{"🇺🇸", "US"}, {"🇨🇦", "CA"}, {"🇯🇵", "JP"}, {"🇸🇬", "SG"},
		{"🇦🇺", "AU"}, {"🇰🇷", "KR"}, {"🇹🇷", "TR"},
	}
	for _, fm := range flagMap {
		if strings.Contains(name, fm.token) {
			return fm.code
		}
	}
	up := strings.ToUpper(name)
	wordMap := []struct {
		token string
		code  string
	}{
		{"GERMANY", "DE"}, {"FRANKFURT", "DE"}, {"NETHERLANDS", "NL"}, {"AMSTERDAM", "NL"},
		{"FINLAND", "FI"}, {"HELSINKI", "FI"}, {"POLAND", "PL"}, {"WARSAW", "PL"},
		{"SWITZERLAND", "CH"}, {"ZURICH", "CH"}, {"UNITED KINGDOM", "GB"}, {"LONDON", "GB"},
		{"SWEDEN", "SE"}, {"STOCKHOLM", "SE"}, {"FRANCE", "FR"}, {"PARIS", "FR"},
		{"AUSTRIA", "AT"}, {"VIENNA", "AT"}, {"CZECH", "CZ"}, {"PRAGUE", "CZ"},
		{"NORWAY", "NO"}, {"DENMARK", "DK"}, {"IRELAND", "IE"}, {"SPAIN", "ES"},
		{"ITALY", "IT"}, {"LITHUANIA", "LT"}, {"LATVIA", "LV"}, {"ESTONIA", "EE"},
		{"ROMANIA", "RO"}, {"BULGARIA", "BG"}, {"UNITED STATES", "US"}, {"USA", "US"},
		{"CANADA", "CA"}, {"JAPAN", "JP"}, {"TOKYO", "JP"}, {"SINGAPORE", "SG"},
	}
	for _, wm := range wordMap {
		if strings.Contains(up, wm.token) {
			return wm.code
		}
	}
	return ""
}

// Score prioritizes protocols that survive strict DPI and lossy Wi-Fi/mobile
// networks (VLESS+Reality first, then VLESS/Trojan+TLS, then Shadowsocks) and
// penalizes nodes tagged with geo-restricted regions.
func (n Node) Score() int {
	s := 0
	switch n.Protocol {
	case "vless":
		if n.Security == "reality" {
			s += 60
		} else if n.Security == "tls" {
			s += 35
		} else {
			s += 10
		}
	case "trojan":
		if n.Security == "reality" {
			s += 50
		} else {
			s += 30
		}
	case "shadowsocks":
		s += 15
	case "vmess":
		if n.Security == "tls" {
			s += 20
		} else {
			s += 5
		}
	}
	if n.Port == 443 {
		s += 10
	}
	if n.Flow == "xtls-rprx-vision" || n.Flow == "xtls-rprx-vision-udp443" {
		s += 12
	}
	switch n.Network {
	case "xhttp", "splithttp", "httpupgrade", "grpc":
		s += 12
	}
	up := strings.ToUpper(n.Name)
	for _, bad := range []string{"🇷🇺", "🇧🇾", "🇨🇳", "🇮🇷", "RUSSIA", "MOSCOW", "BELARUS", "CHINA", "IRAN", "HONG KONG", "🇭🇰"} {
		if strings.Contains(up, bad) {
			s -= 120
			break
		}
	}
	euTagged := false
	for _, eu := range []string{"🇩🇪", "🇳🇱", "🇫🇮", "🇬🇧", "🇸🇪", "🇵🇱", "🇫🇷", "🇨🇭", "🇦🇹", "🇨🇿", "GERMANY", "NETHERLANDS", "FINLAND", "SWEDEN", "POLAND", "FRANCE", "SWITZERLAND"} {
		if strings.Contains(up, eu) {
			s += 25
			euTagged = true
			break
		}
	}
	if !euTagged {
		for _, us := range []string{"🇺🇸", "USA", "UNITED STATES"} {
			if strings.Contains(up, us) {
				s += 10
				break
			}
		}
	}
	return s
}

// ParseNodeURI parses a single vless://, trojan://, ss://, or vmess:// link.
func ParseNodeURI(raw string) (Node, error) {
	raw = strings.TrimSpace(raw)
	if raw == "" || strings.HasPrefix(raw, "#") {
		return Node{}, fmt.Errorf("empty line")
	}
	var (
		n   Node
		err error
	)
	switch {
	case strings.HasPrefix(raw, "vless://"):
		n, err = parseVLESS(raw)
	case strings.HasPrefix(raw, "trojan://"):
		n, err = parseTrojan(raw)
	case strings.HasPrefix(raw, "ss://"):
		n, err = parseShadowsocks(raw)
	case strings.HasPrefix(raw, "vmess://"):
		n, err = parseVMess(raw)
	default:
		return Node{}, fmt.Errorf("unsupported scheme")
	}
	if err != nil {
		return Node{}, err
	}
	if err := validateNode(n); err != nil {
		return Node{}, err
	}
	if n.Country == "" {
		if hint := InferCountryFromName(n.Name); hint != "" && !restrictedCountries[hint] {
			n.Country = hint
		}
	}
	n.URI = raw
	return n, nil
}

func validateNode(n Node) error {
	if n.Host == "" || n.Port <= 0 || n.Port > 65535 {
		return fmt.Errorf("invalid host/port")
	}
	if isBlockedHost(n.Host) {
		return fmt.Errorf("private/local host refused")
	}
	switch n.Network {
	case "", "tcp", "raw", "ws", "grpc", "httpupgrade", "xhttp", "splithttp":
	default:
		return fmt.Errorf("unsupported network %q", n.Network)
	}
	if n.Protocol == "vless" && n.Security == "reality" {
		if n.PBK == "" {
			return fmt.Errorf("reality missing pbk")
		}
		if len(n.SID) > 16 || len(n.SID)%2 != 0 {
			return fmt.Errorf("reality invalid sid")
		}
	}
	return nil
}

func isBlockedHost(host string) bool {
	h := strings.ToLower(strings.Trim(host, "[]"))
	if h == "" || h == "localhost" || strings.HasSuffix(h, ".local") {
		return true
	}
	if ip := net.ParseIP(h); ip != nil {
		return ip.IsLoopback() || ip.IsPrivate() || ip.IsLinkLocalUnicast() ||
			ip.IsLinkLocalMulticast() || ip.IsUnspecified()
	}
	return false
}

func parseVLESS(raw string) (Node, error) {
	u, err := url.Parse(raw)
	if err != nil {
		return Node{}, err
	}
	id := ""
	if u.User != nil {
		id = u.User.Username()
	}
	if id == "" {
		return Node{}, fmt.Errorf("vless missing uuid")
	}
	port, err := strconv.Atoi(u.Port())
	if err != nil {
		return Node{}, fmt.Errorf("vless bad port")
	}
	q := u.Query()
	netType := strings.ToLower(q.Get("type"))
	if netType == "" || netType == "raw" {
		netType = "tcp"
	}
	sec := strings.ToLower(q.Get("security"))
	if sec == "" {
		sec = "none"
	}
	name, _ := url.QueryUnescape(u.Fragment)
	return Node{
		Protocol: "vless",
		Host:     u.Hostname(),
		Port:     port,
		ID:       id,
		Flow:     q.Get("flow"),
		Network:  netType,
		Security: sec,
		SNI:      firstNonEmpty(q.Get("sni"), q.Get("peer")),
		FP:       firstNonEmpty(q.Get("fp"), "chrome"),
		PBK:      q.Get("pbk"),
		SID:      q.Get("sid"),
		SPX:      q.Get("spx"),
		Path:     q.Get("path"),
		WSHeader: q.Get("host"),
		Service:  q.Get("serviceName"),
		ALPN:     q.Get("alpn"),
		Name:     strings.TrimSpace(name),
	}, nil
}

func parseTrojan(raw string) (Node, error) {
	u, err := url.Parse(raw)
	if err != nil {
		return Node{}, err
	}
	pass := ""
	if u.User != nil {
		pass = u.User.Username()
	}
	if pass == "" {
		return Node{}, fmt.Errorf("trojan missing password")
	}
	port, err := strconv.Atoi(u.Port())
	if err != nil {
		return Node{}, fmt.Errorf("trojan bad port")
	}
	q := u.Query()
	netType := strings.ToLower(q.Get("type"))
	if netType == "" || netType == "raw" {
		netType = "tcp"
	}
	sec := strings.ToLower(q.Get("security"))
	if sec == "" {
		sec = "tls"
	}
	name, _ := url.QueryUnescape(u.Fragment)
	return Node{
		Protocol: "trojan",
		Host:     u.Hostname(),
		Port:     port,
		ID:       pass,
		Network:  netType,
		Security: sec,
		SNI:      firstNonEmpty(q.Get("sni"), q.Get("peer"), u.Hostname()),
		FP:       firstNonEmpty(q.Get("fp"), "chrome"),
		PBK:      q.Get("pbk"),
		SID:      q.Get("sid"),
		Path:     q.Get("path"),
		WSHeader: q.Get("host"),
		Service:  q.Get("serviceName"),
		ALPN:     q.Get("alpn"),
		Name:     strings.TrimSpace(name),
	}, nil
}

func parseShadowsocks(raw string) (Node, error) {
	s := strings.TrimPrefix(raw, "ss://")
	name := ""
	if idx := strings.IndexByte(s, '#'); idx >= 0 {
		name, _ = url.QueryUnescape(s[idx+1:])
		s = s[:idx]
	}
	// Strip optional plugin query (we only support plain SS without external plugins)
	if idx := strings.IndexByte(s, '?'); idx >= 0 {
		q := s[idx+1:]
		if strings.Contains(q, "plugin=") {
			return Node{}, fmt.Errorf("ss external plugin unsupported")
		}
		s = s[:idx]
	}
	var method, pass, host string
	var port int
	if at := strings.LastIndexByte(s, '@'); at >= 0 {
		// SIP002: base64(method:pass)@host:port or method:pass@host:port
		userPart := s[:at]
		hostPort := s[at+1:]
		if !strings.Contains(userPart, ":") {
			dec, err := decodeBase64Flexible(userPart)
			if err != nil {
				return Node{}, fmt.Errorf("ss bad base64 userinfo")
			}
			userPart = string(dec)
		}
		colon := strings.IndexByte(userPart, ':')
		if colon <= 0 {
			return Node{}, fmt.Errorf("ss bad userinfo")
		}
		method = userPart[:colon]
		pass = userPart[colon+1:]
		h, pStr, err := net.SplitHostPort(hostPort)
		if err != nil {
			return Node{}, fmt.Errorf("ss bad host:port")
		}
		p, err := strconv.Atoi(pStr)
		if err != nil {
			return Node{}, err
		}
		host, port = h, p
	} else {
		// Legacy: base64(method:pass@host:port)
		dec, err := decodeBase64Flexible(s)
		if err != nil {
			return Node{}, fmt.Errorf("ss bad legacy base64")
		}
		full := string(dec)
		at := strings.LastIndexByte(full, '@')
		if at < 0 {
			return Node{}, fmt.Errorf("ss legacy missing @")
		}
		userPart := full[:at]
		colon := strings.IndexByte(userPart, ':')
		if colon <= 0 {
			return Node{}, fmt.Errorf("ss legacy bad userinfo")
		}
		method = userPart[:colon]
		pass = userPart[colon+1:]
		h, pStr, err := net.SplitHostPort(full[at+1:])
		if err != nil {
			return Node{}, err
		}
		p, err := strconv.Atoi(pStr)
		if err != nil {
			return Node{}, err
		}
		host, port = h, p
	}
	if !isSupportedSSCipher(method) {
		return Node{}, fmt.Errorf("ss unsupported cipher %q", method)
	}
	return Node{
		Protocol: "shadowsocks",
		Host:     host,
		Port:     port,
		ID:       pass,
		Method:   method,
		Network:  "tcp",
		Security: "none",
		Name:     strings.TrimSpace(name),
	}, nil
}

func isSupportedSSCipher(m string) bool {
	switch strings.ToLower(strings.TrimSpace(m)) {
	case "aes-128-gcm", "aes-256-gcm", "chacha20-ietf-poly1305",
		"xchacha20-ietf-poly1305", "2022-blake3-aes-128-gcm",
		"2022-blake3-aes-256-gcm", "2022-blake3-chacha20-poly1305", "none":
		return true
	}
	return false
}

func parseVMess(raw string) (Node, error) {
	b64 := strings.TrimPrefix(raw, "vmess://")
	dec, err := decodeBase64Flexible(b64)
	if err != nil {
		return Node{}, fmt.Errorf("vmess bad base64")
	}
	var v struct {
		PS   string `json:"ps"`
		Add  string `json:"add"`
		Port any    `json:"port"`
		ID   string `json:"id"`
		Net  string `json:"net"`
		Host string `json:"host"`
		Path string `json:"path"`
		TLS  string `json:"tls"`
		SNI  string `json:"sni"`
		SCY  string `json:"scy"`
		FP   string `json:"fp"`
	}
	if err := json.Unmarshal(dec, &v); err != nil {
		return Node{}, err
	}
	var port int
	switch p := v.Port.(type) {
	case float64:
		port = int(p)
	case string:
		port, _ = strconv.Atoi(p)
	}
	netType := strings.ToLower(v.Net)
	if netType == "" {
		netType = "tcp"
	}
	sec := "none"
	if strings.EqualFold(v.TLS, "tls") {
		sec = "tls"
	}
	return Node{
		Protocol: "vmess",
		Host:     strings.TrimSpace(v.Add),
		Port:     port,
		ID:       strings.TrimSpace(v.ID),
		Method:   firstNonEmpty(v.SCY, "auto"),
		Network:  netType,
		Security: sec,
		SNI:      firstNonEmpty(v.SNI, v.Host, v.Add),
		FP:       firstNonEmpty(v.FP, "chrome"),
		Path:     v.Path,
		WSHeader: v.Host,
		Name:     strings.TrimSpace(v.PS),
	}, nil
}

func decodeBase64Flexible(s string) ([]byte, error) {
	s = strings.TrimSpace(s)
	s = strings.ReplaceAll(s, "-", "+")
	s = strings.ReplaceAll(s, "_", "/")
	if m := len(s) % 4; m != 0 {
		s += strings.Repeat("=", 4-m)
	}
	return base64.StdEncoding.DecodeString(s)
}

func firstNonEmpty(vals ...string) string {
	for _, v := range vals {
		if strings.TrimSpace(v) != "" {
			return strings.TrimSpace(v)
		}
	}
	return ""
}

// ParseFeedLines extracts all valid proxy URIs from a raw or base64-encoded feed.
func ParseFeedLines(body []byte) []Node {
	text := strings.TrimSpace(string(body))
	if text == "" {
		return nil
	}
	// If it doesn't contain "://", try base64 subscription decode.
	if !strings.Contains(text, "://") {
		if dec, err := decodeBase64Flexible(strings.ReplaceAll(text, "\n", "")); err == nil {
			text = string(dec)
		}
	}
	var out []Node
	seen := map[string]bool{}
	for _, line := range strings.Split(text, "\n") {
		line = strings.TrimSpace(line)
		if line == "" || strings.HasPrefix(line, "#") {
			continue
		}
		n, err := ParseNodeURI(line)
		if err != nil {
			continue
		}
		k := n.Key()
		if seen[k] {
			continue
		}
		seen[k] = true
		out = append(out, n)
	}
	return out
}

// canUseMux returns true for transports that benefit from Xray connection
// multiplexing over weak Wi-Fi (reusing one warm TLS socket instead of doing
// repeated multi-second TLS handshakes). XTLS Vision, Reality, gRPC, and
// SplitHTTP/XHTTP already handle framing/multiplexing or forbid Mux.
func canUseMux(n Node) bool {
	if n.Security == "reality" {
		return false
	}
	if n.Flow == "xtls-rprx-vision" || n.Flow == "xtls-rprx-vision-udp443" {
		return false
	}
	if n.Protocol == "shadowsocks" {
		return false
	}
	switch n.Network {
	case "grpc", "xhttp", "splithttp":
		return false
	}
	return n.Protocol == "vmess" || n.Protocol == "trojan" || n.Protocol == "vless"
}

// BuildXrayJSON builds a minimal Xray-core JSON configuration with weak-Wi-Fi
// TCP keepalive/NoDelay tuning, Anti-DPI TLS fragmentation, and Xray Mux for
// eligible transports (no inbounds required; traffic dials via core.Dial).
func BuildXrayJSON(n Node) ([]byte, error) {
	var outbound map[string]any
	switch n.Protocol {
	case "vless":
		user := map[string]any{
			"id":         n.ID,
			"encryption": "none",
		}
		if (n.Flow == "xtls-rprx-vision" || n.Flow == "xtls-rprx-vision-udp443") &&
			(n.Network == "tcp" || n.Network == "") &&
			(n.Security == "tls" || n.Security == "reality") {
			user["flow"] = n.Flow
		}
		outbound = map[string]any{
			"tag":      "proxy",
			"protocol": "vless",
			"settings": map[string]any{
				"vnext": []any{map[string]any{
					"address": n.Host,
					"port":    n.Port,
					"users":   []any{user},
				}},
			},
			"streamSettings": buildStreamSettings(n),
		}
	case "trojan":
		outbound = map[string]any{
			"tag":      "proxy",
			"protocol": "trojan",
			"settings": map[string]any{
				"servers": []any{map[string]any{
					"address":  n.Host,
					"port":     n.Port,
					"password": n.ID,
				}},
			},
			"streamSettings": buildStreamSettings(n),
		}
	case "shadowsocks":
		outbound = map[string]any{
			"tag":      "proxy",
			"protocol": "shadowsocks",
			"settings": map[string]any{
				"servers": []any{map[string]any{
					"address":  n.Host,
					"port":     n.Port,
					"method":   n.Method,
					"password": n.ID,
				}},
			},
			"streamSettings": map[string]any{
				"sockopt": baseWeakWifiSockopt(),
			},
		}
	case "vmess":
		outbound = map[string]any{
			"tag":      "proxy",
			"protocol": "vmess",
			"settings": map[string]any{
				"vnext": []any{map[string]any{
					"address": n.Host,
					"port":    n.Port,
					"users": []any{map[string]any{
						"id":       n.ID,
						"security": firstNonEmpty(n.Method, "auto"),
					}},
				}},
			},
			"streamSettings": buildStreamSettings(n),
		}
	default:
		return nil, fmt.Errorf("unsupported protocol: %s", n.Protocol)
	}

	if canUseMux(n) {
		outbound["mux"] = map[string]any{
			"enabled":     true,
			"concurrency": 4,
		}
	}

	outbounds := []any{outbound}
	// Anti-DPI TLS fragmentation outbound for non-Reality TLS servers: splits
	// outgoing TLS ClientHello into small segments to bypass stateful SNI DPI.
	if n.Security == "tls" && n.Protocol != "shadowsocks" {
		outbounds = append(outbounds, map[string]any{
			"tag":      "fragment",
			"protocol": "freedom",
			"settings": map[string]any{
				"fragment": map[string]any{
					"packets":  "tlshello",
					"length":   "10-30",
					"interval": "2-8",
				},
			},
			"streamSettings": map[string]any{
				"sockopt": baseWeakWifiSockopt(),
			},
		})
	}

	cfg := map[string]any{
		"log": map[string]any{
			"loglevel": "none",
		},
		"outbounds": outbounds,
	}
	return json.Marshal(cfg)
}

func baseWeakWifiSockopt() map[string]any {
	return map[string]any{
		"tcpNoDelay":           true,
		"tcpKeepAliveInterval": 15,
		"tcpKeepAliveIdle":     30,
	}
}

func buildStreamSettings(n Node) map[string]any {
	netType := n.Network
	if netType == "" || netType == "raw" {
		netType = "tcp"
	}
	if netType == "xhttp" {
		netType = "splithttp"
	}
	ss := map[string]any{
		"network": netType,
	}
	sockopt := baseWeakWifiSockopt()

	switch n.Security {
	case "reality":
		ss["security"] = "reality"
		rs := map[string]any{
			"serverName":  firstNonEmpty(n.SNI, n.Host),
			"fingerprint": firstNonEmpty(n.FP, "chrome"),
			"publicKey":   n.PBK,
			"shortId":     n.SID,
		}
		if n.SPX != "" {
			rs["spiderX"] = n.SPX
		}
		ss["realitySettings"] = rs
		ss["sockopt"] = sockopt
	case "tls":
		ss["security"] = "tls"
		ts := map[string]any{
			"serverName":    firstNonEmpty(n.SNI, n.WSHeader, n.Host),
			"fingerprint":   firstNonEmpty(n.FP, "chrome"),
			"allowInsecure": false,
		}
		if n.ALPN != "" {
			ts["alpn"] = strings.Split(n.ALPN, ",")
		}
		ss["tlsSettings"] = ts
		sockopt["dialerProxy"] = "fragment"
		ss["sockopt"] = sockopt
	default:
		ss["security"] = "none"
		ss["sockopt"] = sockopt
	}

	switch netType {
	case "ws":
		ws := map[string]any{
			"path": firstNonEmpty(n.Path, "/"),
		}
		if n.WSHeader != "" {
			ws["host"] = n.WSHeader
		}
		ss["wsSettings"] = ws
	case "grpc":
		ss["grpcSettings"] = map[string]any{
			"serviceName": n.Service,
		}
	case "httpupgrade":
		hu := map[string]any{
			"path": firstNonEmpty(n.Path, "/"),
		}
		if n.WSHeader != "" {
			hu["host"] = n.WSHeader
		}
		ss["httpupgradeSettings"] = hu
	case "splithttp":
		sh := map[string]any{
			"path": firstNonEmpty(n.Path, "/"),
		}
		if n.WSHeader != "" {
			sh["host"] = n.WSHeader
		}
		ss["splithttpSettings"] = sh
	}
	return ss
}
