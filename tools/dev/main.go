// dev is the Android-API bridge CLI: it talks to the CoreService
// "dev bridge" over an abstract-namespace unix socket and lets
// scripts (and the agent) use phone features from the shell:
//
//	dev clip get|set <text>
//	dev notify <title> [text]
//	dev share <file>
//	dev toast <text>
//	dev vibrate [ms]
//	dev battery            — JSON {level, charging}
//	dev info               — JSON device snapshot (model, sdk, net)
//	dev diag               — supervisor health JSON (verdict,
//	per-component state, recent events)
//	dev webdesk-url        — the webdesk URL+token (from CoreService)
//
// Wire protocol: one request line "cmd arg\n", one response line
// back (JSON or plain text), then the socket closes. Simple enough
// to debug with busybox nc against the abstract socket.
package main

import (
	"bufio"
	"flag"
	"fmt"
	"io"
	"net"
	"os"
	"strings"
)

const sockName = "antigravity-dev"

func main() {
	flag.Usage = func() {
		fmt.Fprint(os.Stderr, `usage: dev <command> [args]
  clip get | clip set <text>   clipboard read/write
  notify <title> [text]        system notification
  toast <text>                 on-screen toast
  share <file>                 Android share sheet for a file
  vibrate [ms]                 vibration (default 300)
  battery                      battery JSON
  info                         device info JSON
  diag                         supervisor health JSON
  webdesk-url                  webdesk access URL
  open-url <url>               open URL in Android browser
`)
	}
	flag.Parse()
	if flag.NArg() == 0 {
		flag.Usage()
		os.Exit(2)
	}
	var req strings.Builder
	req.WriteString(flag.Arg(0))
	if flag.NArg() > 1 {
		// clip set may carry spaces; join all remaining args
		req.WriteString(" ")
		req.WriteString(strings.Join(flag.Args()[1:], " "))
	}
	conn, err := net.Dial("unix", "@"+sockName)
	if err != nil {
		fmt.Fprintf(os.Stderr, "dev: bridge not reachable (%v)\n"+
			"Is the Antigravity service running?\n", err)
		os.Exit(1)
	}
	defer conn.Close()
	fmt.Fprintln(conn, req.String())
	br := bufio.NewReader(conn)
	line, err := br.ReadString('\n')
	if err != nil && err != io.EOF {
		fmt.Fprintf(os.Stderr, "dev: read: %v\n", err)
		os.Exit(1)
	}
	line = strings.TrimRight(line, "\n")
	if strings.HasPrefix(line, "ERR ") {
		fmt.Fprintln(os.Stderr, "dev: "+strings.TrimPrefix(line, "ERR "))
		os.Exit(1)
	}
	if line != "" {
		fmt.Println(line)
	}
	// extra payload (e.g. clip get text) may follow
	rest, _ := io.ReadAll(br)
	if len(rest) > 0 {
		os.Stdout.Write(rest)
	}
}
