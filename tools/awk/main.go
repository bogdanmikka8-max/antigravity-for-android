// ag-awk: an AWK for the on-device runtime, built on the pure-Go goawk
// interpreter (github.com/benhoyt/goawk, MIT license). toybox ships no
// awk and the bundled static busybox dies with SIGSYS on Android 16
// seccomp — so the base CLI set gets a Go-native awk instead. Static
// arm64 build, no libc, no interpreter: immune to the app seccomp
// filter exactly like every other Go tool in runtime/bin.
//
// CLI follows the classic shape (the subset scripts rely on):
//   awk [-F sep] [-v var=val] 'program' [file ...]
//   awk [-F sep] [-v var=val] -f progfile [file ...]
// plus: --help, --version. Files and "-" (stdin) are handled by goawk's
// own Config.Args machinery — same semantics as real awk.
package main

import (
        "fmt"
        "os"
        "strings"

        "github.com/benhoyt/goawk/interp"
        "github.com/benhoyt/goawk/parser"
)

const version = "ag-awk/1.0 (goawk) — antigravity-for-android v32"

func main() {
        var (
                fs    string   // -F separator
                vars  []string // -v name=val (as name, value pairs)
                srcs  []string // -f progfile contents
                prog  string   // inline program text
                files []string // data files (Config.Args)
        )
        args := os.Args[1:]
        for i := 0; i < len(args); i++ {
                a := args[i]
                switch {
                case a == "--":
                        files = append(files, args[i+1:]...)
                        i = len(args)
                case a == "-F" || a == "--field-separator":
                        if i+1 >= len(args) {
                                usageDie()
                        }
                        i++
                        fs = args[i]
                case strings.HasPrefix(a, "-F") && len(a) > 2:
                        fs = unescape(a[2:])
                case a == "-v":
                        if i+1 >= len(args) {
                                usageDie()
                        }
                        i++
                        name, val := splitVar(args[i])
                        vars = append(vars, name, val)
                case strings.HasPrefix(a, "-v") && len(a) > 2:
                        name, val := splitVar(a[2:])
                        vars = append(vars, name, val)
                case a == "-f" || a == "--file":
                        if i+1 >= len(args) {
                                usageDie()
                        }
                        i++
                        b, err := os.ReadFile(args[i])
                        if err != nil {
                                fmt.Fprintf(os.Stderr, "awk: %v\n", err)
                                os.Exit(2)
                        }
                        srcs = append(srcs, string(b))
                case strings.HasPrefix(a, "-f") && len(a) > 2:
                        b, err := os.ReadFile(a[2:])
                        if err != nil {
                                fmt.Fprintf(os.Stderr, "awk: %v\n", err)
                                os.Exit(2)
                        }
                        srcs = append(srcs, string(b))
                case a == "--version":
                        fmt.Println(version)
                        return
                case a == "-h" || a == "--help":
                        usage()
                        return
                case strings.HasPrefix(a, "-") && a != "-":
                        fmt.Fprintf(os.Stderr, "awk: unknown option %s\n", a)
                        usageDie()
                default:
                        if prog == "" && len(srcs) == 0 {
                                prog = a
                        } else {
                                files = append(files, a)
                        }
                }
        }

        if prog == "" && len(srcs) == 0 {
                usageDie()
        }
        full := strings.Join(srcs, "\n") + "\n" + prog

        progAst, err := parser.ParseProgram([]byte(full), nil)
        if err != nil {
                fmt.Fprintf(os.Stderr, "awk: %v\n", err)
                os.Exit(2)
        }

        config := &interp.Config{
                Stdin:  os.Stdin,
                Output: os.Stdout,
                Error:  os.Stderr,
                Args:   files,
        }
        if fs != "" {
                config.Vars = append(config.Vars, "FS", fs)
        }
        if len(vars) > 0 {
                config.Vars = append(config.Vars, vars...)
        }

        exitCode, err := interp.ExecProgram(progAst, config)
        if err != nil {
                fmt.Fprintf(os.Stderr, "awk: %v\n", err)
                if exitCode != 0 {
                        os.Exit(exitCode)
                }
                os.Exit(2)
        }
        if exitCode != 0 {
                os.Exit(exitCode)
        }
}

// splitVar turns "name=value" into name and value; everything before the
// first '=' is the name (real awk semantics).
func splitVar(s string) (name string, val string) {
        i := strings.IndexByte(s, '=')
        if i < 0 {
                return s, ""
        }
        return s[:i], s[i+1:]
}

// unescape handles the -F'\t' style escapes users pass on the CLI.
func unescape(s string) string {
        r := strings.NewReplacer(`\t`, "\t", `\n`, "\n", `\\`, `\`)
        return r.Replace(s)
}

func usage() {
        fmt.Fprintln(os.Stderr, `usage: awk [-F sep] [-v var=val] 'program' [file ...]
       awk [-F sep] [-v var=val] -f progfile [file ...]
options: -F sep      field separator (e.g. -F'\t')
         -v var=val  assign variable before execution
         -f file     read program from file
         --help / --version`)
}

func usageDie() {
        usage()
        os.Exit(2)
}
