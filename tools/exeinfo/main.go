// exeinfo inspects executable files without running them: PE (.exe),
// ELF and Mach-O. Prints a human summary by default, machine-readable
// JSON with --json. Exits 1 if the file is not a recognized executable.
//
// Built for the Antigravity Android runtime (static arm64, no deps).
package main

import (
	"encoding/json"
	"debug/pe"
	"debug/elf"
	"debug/macho"
	"flag"
	"fmt"
	"io"
	"os"
	"strings"
)

type Info struct {
	File        string   `json:"file"`
	Size        int64    `json:"size"`
	Format      string   `json:"format"`            // pe | elf | macho
	Arch        string   `json:"arch"`              // x86, x86_64, arm, arm64, riscv64...
	Subsys      string   `json:"subsystem,omitempty"` // pe only: console, gui...
	Bitness     int      `json:"bitness"`           // 32 / 64
	DotNet      bool     `json:"dotnet"`            // PE: CLR header present
	Imports     []string `json:"imports,omitempty"` // DLL names (PE) / needed (ELF)
	Sections    int      `json:"sections"`
	Entry       string   `json:"entry,omitempty"`
	Static      bool     `json:"static,omitempty"`  // ELF: statically linked
	Stripped    bool     `json:"stripped,omitempty"`
	Truncated   bool     `json:"truncated,omitempty"` // file cut short
	Error       string   `json:"error,omitempty"`
}

func main() {
	jsonOut := flag.Bool("json", false, "machine-readable JSON output")
	flag.Usage = func() {
		fmt.Fprintln(os.Stderr, "usage: exeinfo [--json] <file> [file...]")
		os.Exit(2)
	}
	flag.Parse()
	if flag.NArg() == 0 {
		flag.Usage()
	}
	fail := false
	for _, path := range flag.Args() {
		info, err := inspect(path)
		if err != nil {
			info = &Info{File: path, Error: err.Error()}
			fail = true
		}
		if *jsonOut {
			b, _ := json.Marshal(info)
			fmt.Println(string(b))
		} else {
			human(info)
		}
		if info.Truncated {
			fail = true
		}
	}
	if fail {
		os.Exit(1)
	}
}

func human(i *Info) {
	if i.Error != "" {
		fmt.Printf("%s: ERROR %s\n", i.File, i.Error)
		return
	}
	fmt.Printf("%s: %s %s %d-bit", i.File, i.Format, i.Arch, i.Bitness)
	switch {
	case i.Format == "pe" && i.Subsys != "":
		fmt.Printf(" subsystem=%s", i.Subsys)
	case i.Format == "elf" && i.Static:
		fmt.Print(" static")
	}
	if i.DotNet {
		fmt.Print(" .NET")
	}
	fmt.Printf(", %d sections", i.Sections)
	if len(i.Imports) > 0 {
		fmt.Printf(", imports: %s", strings.Join(i.Imports, ", "))
	}
	if i.Truncated {
		fmt.Print(" [TRUNCATED]")
	}
	fmt.Println()
}

func inspect(path string) (*Info, error) {
	f, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	st, err := f.Stat()
	if err != nil {
		return nil, err
	}
	i := &Info{File: path, Size: st.Size()}
	if st.Size() < 4 {
		return i, fmt.Errorf("too small (%d bytes) — not an executable", st.Size())
	}
	var magic [4]byte
	if _, err := io.ReadFull(f, magic[:]); err != nil {
		return nil, err
	}
	switch {
	case magic[0] == 'M' && magic[1] == 'Z':
		return inspectPE(path, i)
	case magic[0] == 0x7f && string(magic[1:]) == "ELF":
		return inspectELF(path, i)
	case magic[0] == 0xcf && magic[1] == 0xfa ||
		magic[0] == 0xca && magic[1] == 0xfe:
		return inspectMacho(path, i)
	default:
		return i, fmt.Errorf("unknown format (magic %x) — not PE/ELF/Mach-O", magic)
	}
}

func inspectPE(path string, i *Info) (*Info, error) {
	i.Format = "pe"
	r, err := pe.Open(path)
	if err != nil {
		if strings.Contains(err.Error(), "truncated") || strings.Contains(err.Error(), "EOF") {
			i.Truncated = true
			i.Error = "truncated PE file"
			return i, nil
		}
		i.Error = err.Error()
		return i, nil
	}
	defer r.Close()
	switch r.OptionalHeader.(type) {
	case *pe.OptionalHeader32:
		i.Bitness = 32
	case *pe.OptionalHeader64:
		i.Bitness = 64
	}
	switch h := r.FileHeader.Machine; h {
	case pe.IMAGE_FILE_MACHINE_I386:
		i.Arch = "x86"
	case pe.IMAGE_FILE_MACHINE_AMD64:
		i.Arch = "x86_64"
	case pe.IMAGE_FILE_MACHINE_ARMNT:
		i.Arch = "arm"
	case pe.IMAGE_FILE_MACHINE_ARM64:
		i.Arch = "arm64"
	default:
		i.Arch = fmt.Sprintf("machine-0x%x", uint16(h))
	}
	i.Sections = len(r.Sections)
	// Subsystem + .NET flag live in the optional header data directories.
	var oh interface{ Subsystem() uint16 }
	_ = oh // (kept simple below)
	switch o := r.OptionalHeader.(type) {
	case *pe.OptionalHeader64:
		i.Subsys = peSubsys(o.Subsystem)
		if o.NumberOfRvaAndSizes >= 15 && o.DataDirectory[14].Size != 0 {
			i.DotNet = true // IMAGE_DIRECTORY_ENTRY_COM descriptor
		}
		i.Entry = fmt.Sprintf("0x%x", o.AddressOfEntryPoint)
	case *pe.OptionalHeader32:
		i.Subsys = peSubsys(o.Subsystem)
		if o.NumberOfRvaAndSizes >= 15 && o.DataDirectory[14].Size != 0 {
			i.DotNet = true
		}
		i.Entry = fmt.Sprintf("0x%x", o.AddressOfEntryPoint)
	}
	imps, err := r.ImportedSymbols()
	if err == nil {
		seen := map[string]bool{}
		for _, s := range imps {
			// DLL names only — the symbol list is huge and noisy; which
			// DLLs a binary binds to is the useful signal (e.g. spotting
			// GUI vs console, or a half-written file with none).
			// debug/pe formats entries "Symbol:DLL" (older Go: "DLL!Symbol").
			dll := s
			if idx := strings.LastIndex(s, ":"); idx >= 0 && idx < len(s)-1 {
				dll = strings.ToLower(s[idx+1:])
			} else if idx := strings.LastIndex(s, "!"); idx > 0 {
				dll = strings.ToLower(s[:idx])
			}
			if !seen[dll] {
				seen[dll] = true
				i.Imports = append(i.Imports, dll)
			}
		}
	}
	return i, nil
}

func peSubsys(s uint16) string {
	switch s {
	case 2:
		return "gui"
	case 3:
		return "console"
	case 9:
		return "efi"
	case 10, 12:
		return "boot"
	default:
		return fmt.Sprintf("subsys-%d", s)
	}
}

func inspectELF(path string, i *Info) (*Info, error) {
	i.Format = "elf"
	r, err := elf.Open(path)
	if err != nil {
		if strings.Contains(err.Error(), "truncated") || strings.Contains(err.Error(), "EOF") {
			i.Truncated = true
			i.Error = "truncated ELF file"
			return i, nil
		}
		i.Error = err.Error()
		return i, nil
	}
	defer r.Close()
	i.Arch = r.Machine.String()
	i.Bitness = 64
	if r.Class == elf.ELFCLASS32 {
		i.Bitness = 32
	}
	i.Sections = len(r.Sections)
	i.Entry = fmt.Sprintf("0x%x", r.Entry)
	if libs, err := r.DynString(elf.DT_NEEDED); err == nil {
		i.Imports = libs
	}
	if len(r.Sections) > 0 && r.Section(".interp") == nil {
		i.Static = true // no interpreter path => static binary
	}
	i.Stripped = r.Section(".debug_info") == nil
	return i, nil
}

func inspectMacho(path string, i *Info) (*Info, error) {
	i.Format = "macho"
	r, err := macho.Open(path)
	if err != nil {
		i.Error = err.Error()
		return i, nil
	}
	defer r.Close()
	i.Arch = r.Cpu.String()
	i.Bitness = 64
	if r.Magic == macho.Magic32 {
		i.Bitness = 32
	}
	i.Sections = 0
	for _, s := range r.Sections {
		_ = s
		i.Sections++
	}
	// Dylibs live in LC_LOAD_DYLIB load commands.
	for _, l := range r.Loads {
		if dylib, ok := l.(*macho.Dylib); ok {
			i.Imports = append(i.Imports, dylib.Name)
		}
	}
	return i, nil
}
