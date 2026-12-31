// ag-curl: a static, dependency-free HTTPS client for the on-device
// runtime. Real curl cannot ship as a static glibc binary (Android 16
// seccomp kills those with SIGSYS) and toybox has no curl at all, so the
// base CLI set gets this Go-native equivalent. It verifies TLS against
// the CA bundle the runtime ships (SSL_CERT_FILE / CURL_CA_BUNDLE /
// --cacert) so github.com and friends just work, honors proxy env vars
// (HTTP_PROXY/HTTPS_PROXY/NO_PROXY), and falls back to $HOME/etc/resolv.conf
// (plus public DNS) when /etc/resolv.conf is absent on Android.
//
// Supported flags (including combined short flags like -fsSL and flags after URL):
//   -o FILE / -O        output file (remote name with -O)
//   -L / --location     follow redirects
//   -I / --head         HEAD request, print headers
//   -i / --include      include response headers in output
//   -s / -S             silent / show errors
//   -f / --fail         fail on HTTP >= 400 (exit 22, no body output)
//   -k / --insecure     skip TLS verification
//   -v / --verbose      verbose headers to stderr
//   -X METHOD           request method override
//   -d DATA | -d @FILE  request body
//   -H "K: V"           extra header (repeatable)
//   -A UA               user agent
//   -b NAME=VAL         cookie (repeatable)
//   -u USER:PASS|TOKEN  basic auth
//   -T FILE             upload (implies PUT)
//   -m SEC              overall timeout (seconds)
//   --connect-timeout S connect timeout (seconds)
//   -x URL / --proxy    explicit proxy URL
//   --retry N           retry transient failures N times
//   --cacert FILE       explicit CA bundle
//   -w FORMAT           write-out (\n, %{http_code}, %{size_download},
//                        %{url_effective}, %{content_type})
//   --compressed        request gzip encoding
//   -0 / --http1.1      force HTTP/1.1
package main

import (
	"bufio"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"
)

var version = "agcurl/1.1 (antigravity-for-android v33)"

type options struct {
	out            string
	remoteName     bool
	follow         bool
	head           bool
	include        bool
	silent         bool
	showErr        bool
	fail           bool
	insecure       bool
	verbose        bool
	method         string
	data           string
	hasData        bool
	headers        []string
	cookies        []string
	ua             string
	auth           string
	uploadFile     string
	timeoutSec     float64
	connectSec     float64
	cacert         string
	writeOut       string
	proxyURL       string
	retries        int
	force11        bool
	compressed     bool
	showHelp       bool
	urls           []string
}

func parseArgs(argv []string) (*options, error) {
	opts := &options{connectSec: 10}
	endOfFlags := false

	needVal := func(name string, attached string, i *int) (string, error) {
		if attached != "" {
			return attached, nil
		}
		if *i+1 >= len(argv) {
			return "", fmt.Errorf("option %s: requires parameter", name)
		}
		*i++
		return argv[*i], nil
	}

	applyValueFlag := func(name, val string) error {
		switch name {
		case "-o", "--output":
			opts.out = val
		case "-X", "--request":
			opts.method = val
		case "-d", "--data", "--data-raw", "--data-binary", "--data-ascii":
			if opts.hasData {
				opts.data += "&" + val
			} else {
				opts.data = val
				opts.hasData = true
			}
		case "-H", "--header":
			opts.headers = append(opts.headers, val)
		case "-A", "--user-agent":
			opts.ua = val
		case "-b", "--cookie":
			opts.cookies = append(opts.cookies, val)
		case "-u", "--user":
			opts.auth = val
		case "-T", "--upload-file":
			opts.uploadFile = val
		case "-m", "--max-time":
			f, err := strconv.ParseFloat(val, 64)
			if err != nil {
				return fmt.Errorf("invalid timeout %q: %w", val, err)
			}
			opts.timeoutSec = f
		case "--connect-timeout":
			f, err := strconv.ParseFloat(val, 64)
			if err != nil {
				return fmt.Errorf("invalid connect-timeout %q: %w", val, err)
			}
			opts.connectSec = f
		case "--cacert":
			opts.cacert = val
		case "-w", "--write-out":
			opts.writeOut = val
		case "-x", "--proxy":
			opts.proxyURL = val
		case "--retry":
			n, err := strconv.Atoi(val)
			if err != nil || n < 0 {
				return fmt.Errorf("invalid retry count %q", val)
			}
			opts.retries = n
		default:
			return fmt.Errorf("unknown option: %s", name)
		}
		return nil
	}

	for i := 0; i < len(argv); i++ {
		arg := argv[i]
		if endOfFlags || !strings.HasPrefix(arg, "-") || arg == "-" {
			opts.urls = append(opts.urls, arg)
			continue
		}
		if arg == "--" {
			endOfFlags = true
			continue
		}
		if strings.HasPrefix(arg, "--") {
			name := arg
			attached := ""
			hasEq := false
			if eq := strings.IndexByte(arg, '='); eq >= 0 {
				name = arg[:eq]
				attached = arg[eq+1:]
				hasEq = true
			}
			switch name {
			case "--help":
				opts.showHelp = true
			case "--remote-name":
				opts.remoteName = true
			case "--location":
				opts.follow = true
			case "--head":
				opts.head = true
			case "--include":
				opts.include = true
			case "--silent":
				opts.silent = true
			case "--show-error":
				opts.showErr = true
			case "--fail":
				opts.fail = true
			case "--insecure":
				opts.insecure = true
			case "--verbose":
				opts.verbose = true
			case "--compressed":
				opts.compressed = true
			case "--http1.0", "--http1.1":
				opts.force11 = true
			case "--output", "--request", "--data", "--data-raw", "--data-binary",
				"--data-ascii", "--header", "--user-agent", "--cookie", "--user",
				"--upload-file", "--max-time", "--connect-timeout", "--cacert",
				"--write-out", "--proxy", "--retry":
				var val string
				var err error
				if hasEq {
					val = attached
				} else {
					val, err = needVal(name, "", &i)
					if err != nil {
						return nil, err
					}
				}
				if err := applyValueFlag(name, val); err != nil {
					return nil, err
				}
			default:
				return nil, fmt.Errorf("unknown option: %s", name)
			}
			continue
		}

		// Short flag(s): support combined clusters like -fsSL and attached values like -oFILE.
		cluster := arg[1:]
		for j := 0; j < len(cluster); j++ {
			ch := cluster[j]
			rest := cluster[j+1:]
			switch ch {
			case 'h':
				opts.showHelp = true
			case 'O':
				opts.remoteName = true
			case 'L':
				opts.follow = true
			case 'I':
				opts.head = true
			case 'i':
				opts.include = true
			case 's':
				opts.silent = true
			case 'S':
				opts.showErr = true
			case 'f':
				opts.fail = true
			case 'k':
				opts.insecure = true
			case 'v':
				opts.verbose = true
			case '0':
				opts.force11 = true
			case 'o', 'X', 'd', 'H', 'A', 'b', 'u', 'T', 'm', 'w', 'x':
				val, err := needVal("-"+string(ch), rest, &i)
				if err != nil {
					return nil, err
				}
				if err := applyValueFlag("-"+string(ch), val); err != nil {
					return nil, err
				}
				j = len(cluster) // rest of cluster consumed as value
			default:
				return nil, fmt.Errorf("unknown option: -%c", ch)
			}
		}
	}
	return opts, nil
}

func main() {
	opts, err := parseArgs(os.Args[1:])
	if err != nil {
		fmt.Fprintf(os.Stderr, "curl: %v\n", err)
		usage()
		os.Exit(2)
	}
	if opts.showHelp || len(opts.urls) == 0 {
		usage()
		if opts.showHelp {
			os.Exit(0)
		}
		os.Exit(2)
	}
	rawURL := opts.urls[0]

	// Request body: -d DATA | -d @FILE | -T FILE
	var bodyBytes []byte
	hasBody := false
	if opts.hasData {
		if strings.HasPrefix(opts.data, "@") {
			p := strings.TrimPrefix(opts.data, "@")
			var b []byte
			var err error
			if p == "-" {
				b, err = io.ReadAll(os.Stdin)
			} else {
				b, err = os.ReadFile(p)
			}
			if err != nil {
				die(err)
			}
			bodyBytes = b
		} else {
			bodyBytes = []byte(opts.data)
		}
		hasBody = true
	}
	if opts.uploadFile != "" {
		b, err := os.ReadFile(opts.uploadFile)
		if err != nil {
			die(err)
		}
		bodyBytes = b
		hasBody = true
		if opts.method == "" {
			opts.method = http.MethodPut
		}
	}

	methodName := opts.method
	if methodName == "" {
		switch {
		case opts.head:
			methodName = http.MethodHead
		case hasBody:
			methodName = http.MethodPost
		default:
			methodName = http.MethodGet
		}
	}

	// TLS: explicit CA bundle first, then env (SSL_CERT_FILE /
	// CURL_CA_BUNDLE — the runtime sets SSL_CERT_FILE), else system pool.
	tlsConf := &tls.Config{InsecureSkipVerify: opts.insecure} //nolint
	if !opts.insecure {
		caFile := firstNonEmpty(opts.cacert,
			os.Getenv("SSL_CERT_FILE"),
			os.Getenv("CURL_CA_BUNDLE"))
		pool, err := x509.SystemCertPool()
		if err != nil || pool == nil {
			pool = x509.NewCertPool()
		}
		if caFile != "" {
			if pem, err := os.ReadFile(caFile); err == nil {
				pool.AppendCertsFromPEM(pem)
			} else {
				warn("cacert %s unreadable: %v", caFile, err)
			}
		}
		tlsConf.RootCAs = pool
	}

	proxyFn := http.ProxyFromEnvironment
	if opts.proxyURL != "" {
		puStr := opts.proxyURL
		if !strings.Contains(puStr, "://") {
			puStr = "http://" + puStr
		}
		pu, err := url.Parse(puStr)
		if err != nil {
			die(fmt.Errorf("invalid proxy %q: %w", opts.proxyURL, err))
		}
		proxyFn = http.ProxyURL(pu)
	}

	connectTimeout := time.Duration(opts.connectSec * float64(time.Second))
	if connectTimeout <= 0 {
		connectTimeout = 10 * time.Second
	}

	transport := &http.Transport{
		Proxy:               proxyFn,
		TLSClientConfig:     tlsConf,
		ForceAttemptHTTP2:   !opts.force11,
		TLSHandshakeTimeout: 15 * time.Second,
		DialContext:         androidDialContext(connectTimeout),
	}
	if opts.force11 {
		transport.ForceAttemptHTTP2 = false
		transport.TLSNextProto = map[string]func(string, *tls.Conn) http.RoundTripper{}
	}

	client := &http.Client{Transport: transport}
	if opts.follow {
		client.CheckRedirect = func(req *http.Request, via []*http.Request) error {
			if len(via) >= 20 {
				return fmt.Errorf("stopped after 20 redirects")
			}
			return nil
		}
	} else {
		client.CheckRedirect = func(req *http.Request, via []*http.Request) error {
			return http.ErrUseLastResponse // return the redirect as-is
		}
	}
	if opts.timeoutSec > 0 {
		client.Timeout = time.Duration(opts.timeoutSec * float64(time.Second))
	}

	hdr := http.Header{}
	hdr.Set("User-Agent", firstNonEmpty(opts.ua, version))
	if opts.compressed {
		hdr.Set("Accept-Encoding", "gzip, deflate")
	}
	for _, h := range opts.headers {
		i := strings.Index(h, ":")
		if i < 0 {
			continue
		}
		k := strings.TrimSpace(h[:i])
		v := strings.TrimSpace(h[i+1:])
		if strings.EqualFold(k, "User-Agent") || strings.EqualFold(k, "Authorization") || strings.EqualFold(k, "Content-Type") {
			hdr.Set(k, v)
		} else {
			hdr.Add(k, v)
		}
	}
	for _, c := range opts.cookies {
		if !strings.Contains(c, "=") {
			continue
		}
		if existing := hdr.Get("Cookie"); existing != "" {
			hdr.Set("Cookie", existing+"; "+c)
		} else {
			hdr.Set("Cookie", c)
		}
	}
	if hasBody && hdr.Get("Content-Type") == "" && !looksJSONish(string(bodyBytes)) {
		hdr.Set("Content-Type", "application/x-www-form-urlencoded")
	}
	if opts.auth != "" {
		u := opts.auth
		if !strings.Contains(u, ":") {
			u += ":x-oauth-basic" // curl: bare token means token:password
		}
		hdr.Set("Authorization", "Basic "+base64.StdEncoding.EncodeToString([]byte(u)))
	}

	var resp *http.Response
	var reqErr error
	attempts := opts.retries + 1
	for attempt := 0; attempt < attempts; attempt++ {
		var bodyReader io.Reader
		if hasBody {
			bodyReader = strings.NewReader(string(bodyBytes))
		}
		req, err := http.NewRequest(methodName, rawURL, bodyReader)
		if err != nil {
			die(err)
		}
		req.Header = hdr.Clone()
		if opts.verbose {
			fmt.Fprintf(os.Stderr, "> %s %s\n", req.Method, req.URL.String())
			for k, vv := range req.Header {
				for _, v := range vv {
					fmt.Fprintf(os.Stderr, "> %s: %s\n", k, v)
				}
			}
		}
		resp, reqErr = client.Do(req)
		if reqErr == nil && (resp.StatusCode < 500 || attempt == attempts-1) {
			break
		}
		if resp != nil {
			io.Copy(io.Discard, resp.Body)
			resp.Body.Close()
		}
		if attempt < attempts-1 {
			time.Sleep(time.Duration(attempt+1) * time.Second)
		}
	}
	if reqErr != nil {
		if !opts.silent || opts.showErr {
			fmt.Fprintf(os.Stderr, "curl: (%v) %s\n", reqErr, rawURL)
		}
		os.Exit(7)
	}
	defer resp.Body.Close()

	effectiveURL := rawURL
	if resp.Request != nil && resp.Request.URL != nil {
		effectiveURL = resp.Request.URL.String()
	}

	if opts.verbose {
		printHeadersPrefix(resp, os.Stderr, "< ")
	}

	if opts.head {
		printHeaders(resp, os.Stdout)
		if opts.writeOut != "" {
			emitWriteOut(opts.writeOut, resp, effectiveURL, 0)
		}
		os.Exit(0)
	}

	if opts.fail && resp.StatusCode >= 400 {
		io.Copy(io.Discard, resp.Body)
		if !opts.silent || opts.showErr {
			fmt.Fprintf(os.Stderr,
				"curl: (22) The requested URL returned error: %d\n", resp.StatusCode)
		}
		if opts.writeOut != "" {
			emitWriteOut(opts.writeOut, resp, effectiveURL, 0)
		}
		os.Exit(22)
	}

	var outW io.Writer = os.Stdout
	var outFile *os.File
	name := opts.out
	if opts.remoteName {
		name = remoteFilename(effectiveURL)
	}
	if name != "" && name != "-" {
		f, err := os.Create(name)
		if err != nil {
			die(err)
		}
		outFile = f
		outW = f
	}

	if opts.include {
		printHeaders(resp, outW)
	}
	n, copyErr := io.Copy(outW, resp.Body)
	if outFile != nil {
		if cerr := outFile.Close(); copyErr == nil {
			copyErr = cerr
		}
	}
	if copyErr != nil {
		if !opts.silent || opts.showErr {
			fmt.Fprintf(os.Stderr, "curl: (%v) %s\n", copyErr, rawURL)
		}
		os.Exit(18)
	}
	if opts.writeOut != "" {
		emitWriteOut(opts.writeOut, resp, effectiveURL, n)
	}
	os.Exit(0)
}

// androidDialContext builds a DialContext with a pure-Go DNS resolver that
// reads nameservers from $HOME/etc/resolv.conf, $HOME/runtime/etc/resolv.conf,
// or /etc/resolv.conf, falling back to public DNS (8.8.8.8 / 1.1.1.1).
// Prevents Go's default [::1]:53 failure when /etc/resolv.conf is absent on Android.
func androidDialContext(timeout time.Duration) func(ctx context.Context, network, addr string) (net.Conn, error) {
	servers := readNameservers()
	resolver := &net.Resolver{
		PreferGo: true,
		Dial: func(ctx context.Context, network, _ string) (net.Conn, error) {
			d := &net.Dialer{Timeout: 3 * time.Second}
			var lastErr error
			for _, ns := range servers {
				conn, err := d.DialContext(ctx, network, net.JoinHostPort(ns, "53"))
				if err == nil {
					return conn, nil
				}
				lastErr = err
			}
			if lastErr != nil {
				return nil, lastErr
			}
			return d.DialContext(ctx, network, "8.8.8.8:53")
		},
	}
	dialer := &net.Dialer{
		Timeout:   timeout,
		KeepAlive: 30 * time.Second,
		Resolver:  resolver,
	}
	return dialer.DialContext
}

func readNameservers() []string {
	var paths []string
	if home := os.Getenv("HOME"); home != "" {
		paths = append(paths,
			filepath.Join(home, "etc", "resolv.conf"),
			filepath.Join(home, "runtime", "etc", "resolv.conf"),
		)
	}
	paths = append(paths, "/etc/resolv.conf")

	seen := map[string]bool{}
	var out []string
	for _, p := range paths {
		f, err := os.Open(p)
		if err != nil {
			continue
		}
		sc := bufio.NewScanner(f)
		for sc.Scan() {
			line := strings.TrimSpace(sc.Text())
			if line == "" || strings.HasPrefix(line, "#") || strings.HasPrefix(line, ";") {
				continue
			}
			fields := strings.Fields(line)
			if len(fields) >= 2 && fields[0] == "nameserver" {
				ip := fields[1]
				if net.ParseIP(ip) != nil && !seen[ip] {
					seen[ip] = true
					out = append(out, ip)
				}
			}
		}
		f.Close()
		if len(out) > 0 {
			break
		}
	}
	for _, fb := range []string{"8.8.8.8", "1.1.1.1"} {
		if !seen[fb] {
			out = append(out, fb)
		}
	}
	return out
}

func firstNonEmpty(xs ...string) string {
	for _, x := range xs {
		if x != "" {
			return x
		}
	}
	return ""
}

func looksJSONish(s string) bool {
	t := strings.TrimSpace(s)
	return strings.HasPrefix(t, "{") || strings.HasPrefix(t, "[")
}

func printHeaders(resp *http.Response, w io.Writer) {
	printHeadersPrefix(resp, w, "")
}

func printHeadersPrefix(resp *http.Response, w io.Writer, prefix string) {
	fmt.Fprintf(w, "%s%s %s\n", prefix, resp.Proto, resp.Status)
	for k, vv := range resp.Header {
		for _, v := range vv {
			fmt.Fprintf(w, "%s%s: %s\n", prefix, k, v)
		}
	}
	fmt.Fprintln(w, prefix)
}

func emitWriteOut(f string, resp *http.Response, u string, n int64) {
	r := strings.NewReplacer(
		`\n`, "\n",
		`%{http_code}`, strconv.Itoa(resp.StatusCode),
		`%{size_download}`, strconv.FormatInt(n, 10),
		`%{url_effective}`, u,
		`%{content_type}`, resp.Header.Get("Content-Type"),
		`%{err}`, "",
	)
	fmt.Fprint(os.Stdout, r.Replace(f))
}

func remoteFilename(u string) string {
	pu, err := url.Parse(u)
	if err != nil {
		return "download"
	}
	base := filepath.Base(pu.Path)
	if base == "" || base == "/" || base == "." {
		base = "download"
	}
	return base
}

func die(err error) {
	fmt.Fprintln(os.Stderr, "curl:", err)
	os.Exit(1)
}

func warn(format string, args ...interface{}) {
	fmt.Fprintf(os.Stderr, "curl: "+format+"\n", args...)
}

func usage() {
	fmt.Fprintln(os.Stderr, `usage: curl [options] URL
options: -o FILE -O -L -I -i -s -S -f -k -v -X METHOD -d DATA|@FILE
         -H 'K: V' -A UA -b NAME=VAL -u USER[:PASS] -T FILE -m SEC
         --connect-timeout SEC -x PROXY --retry N --cacert FILE
         --compressed -w FORMAT -0`)
}
