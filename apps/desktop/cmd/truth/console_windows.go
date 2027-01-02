package main

import (
	"bufio"
	"io"
	"os"
	"os/exec"
	"runtime"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"unsafe"
)

var (
	kernel  = syscall.NewLazyDLL("kernel32.dll")
	ole     = syscall.NewLazyDLL("ole32.dll")
	setMode = kernel.NewProc("SetConsoleMode")
	title   = kernel.NewProc("SetConsoleTitleW")
	flush   = kernel.NewProc("FlushConsoleInputBuffer")
	playWav = syscall.NewLazyDLL("winmm.dll").NewProc("PlaySoundW")
	start   = ole.NewProc("CoInitializeEx")
	create  = ole.NewProc("CoCreateInstance")
)

const (
	modeLine     = 0x0002 // ENABLE_LINE_INPUT
	modeEcho     = 0x0004 // ENABLE_ECHO_INPUT
	modeKeys     = 0x0001 // ENABLE_PROCESSED_INPUT
	modeExtended = 0x0080 // ENABLE_EXTENDED_FLAGS
	modeEscapes  = 0x0004 // ENABLE_VIRTUAL_TERMINAL_PROCESSING, for the output
)

// prepareConsole turns the selection with the mouse off: a click into the window would stop the program.
func prepareConsole() {
	setMode.Call(uintptr(syscall.Stdin), modeKeys|modeLine|modeEcho|modeExtended)
	if t, err := syscall.UTF16PtrFromString(wordsTitle); err == nil {
		title.Call(uintptr(unsafe.Pointer(t)))
	}
}

// clearsScreen tells if the console understands the codes that clear it.
func clearsScreen() bool {
	var mode uint32
	if syscall.GetConsoleMode(syscall.Stdout, &mode) != nil {
		return false
	}
	ok, _, _ := setMode.Call(uintptr(syscall.Stdout), uintptr(mode|modeEscapes))
	return ok != 0
}

// waitForEnter forgets the keys that were pressed before. It returns false when there is no keyboard.
func waitForEnter() bool {
	flush.Call(uintptr(syscall.Stdin))
	_, err := bufio.NewReader(os.Stdin).ReadString('\n')
	return err == nil
}

// beep does not wait for the end of the sound. The function Beep of Windows is silent on some computers.
func beep(s sound) {
	const memory, noOther = 4, 2 // SND_MEMORY, SND_NODEFAULT
	file := tones(s)
	go func() { playWav.Call(uintptr(unsafe.Pointer(&file[0])), 0, memory|noOther) }()
}

// The voice of Windows is used in a second process of this program. When it does not work on some computer, or even
// crashes, the measurement goes on.
const voiceArg = "-voice"

type child struct {
	text chan string
	why  atomic.Uint32 // the code of Windows when there is no voice; 0: there is one
}

func newVoice() voice {
	c := &child{text: make(chan string, 4)}
	c.why.Store(1)
	exe, err := os.Executable()
	if err != nil {
		return c
	}
	cmd := exec.Command(exe, voiceArg)
	cmd.SysProcAttr = &syscall.SysProcAttr{CreationFlags: 0x08000000} // CREATE_NO_WINDOW
	in, err := cmd.StdinPipe()
	if err != nil || cmd.Start() != nil {
		return c
	}
	c.why.Store(0)
	go func() {
		for text := range c.text {
			io.WriteString(in, text+"\n")
		}
	}()
	go func() {
		cmd.Wait()
		c.why.Store(max(1, uint32(cmd.ProcessState.ExitCode())))
	}()
	return c
}

func (c *child) Say(text, english string) {
	// Never wait here: a sound device that hangs must not stop the reading of the poses.
	select {
	case c.text <- text + "\t" + english:
	default:
	}
}

func (c *child) Silent() uint32 { return c.why.Load() }

func (c *child) Chinese() bool { return speaksChinese() }

// speaksChinese looks for a Chinese voice. Without one Windows says nothing, and calls that a success.
var speaksChinese = sync.OnceValue(func() bool {
	open := func(root syscall.Handle, path string) (key syscall.Handle) {
		if p, err := syscall.UTF16PtrFromString(path); err != nil || syscall.RegOpenKeyEx(root, p, 0, syscall.KEY_READ, &key) != nil {
			return 0
		}
		return key
	}
	voices := open(syscall.HKEY_LOCAL_MACHINE, `SOFTWARE\Microsoft\Speech\Voices\Tokens`)
	defer syscall.RegCloseKey(voices)
	value, _ := syscall.UTF16PtrFromString("Language")
	for i := uint32(0); ; i++ {
		var name, text [256]uint16
		n, size := uint32(len(name)), uint32(2*len(text)-2)
		if syscall.RegEnumKeyEx(voices, i, &name[0], &n, nil, nil, nil, nil) != nil {
			return false
		}
		key := open(voices, syscall.UTF16ToString(name[:])+`\Attributes`)
		err := syscall.RegQueryValueEx(key, value, nil, nil, (*byte)(unsafe.Pointer(&text[0])), &size)
		syscall.RegCloseKey(key)
		// 804 is the Chinese of the mainland. A voice can have several languages.
		if err == nil && slices.Contains(strings.Split(syscall.UTF16ToString(text[:]), ";"), "804") {
			return true
		}
	}
})

var (
	classVoice = syscall.GUID{Data1: 0x96749377, Data2: 0x3391, Data3: 0x11d2, Data4: [8]byte{0x9e, 0xe3, 0x00, 0xc0, 0x4f, 0x79, 0x73, 0x96}}
	typeVoice  = syscall.GUID{Data1: 0x6c44df74, Data2: 0x72b9, Data3: 0x4992, Data4: [8]byte{0xa1, 0xec, 0xef, 0x99, 0x6e, 0x04, 0x22, 0xd4}}
)

const (
	entryRelease = 2  // in the function table of IUnknown
	entrySpeak   = 20 // in that of ISpVoice
	speakAsync   = 1
	speakPurge   = 2
	speakXML     = 8
)

// speak is the second process: it says each line that comes in, and drops the one before. It ends with the first one.
func speak(in io.Reader) {
	runtime.LockOSThread()
	start.Call(0, 0) // COINIT_MULTITHREADED: no message loop is needed
	var v uintptr
	say := func(text string, flags uintptr) uintptr {
		t, err := syscall.UTF16PtrFromString(text)
		if err != nil {
			return 0
		}
		r, _, _ := syscall.SyscallN(entry(v, entrySpeak), v, uintptr(unsafe.Pointer(t)), flags, 0)
		return r
	}
	quiet := func() {
		if v != 0 {
			say("", speakAsync|speakPurge)
			syscall.SyscallN(entry(v, entryRelease), v)
			v = 0
		}
	}
	// Without this the sentence goes on after the window is closed, and the process with it.
	defer quiet()
	lines := bufio.NewScanner(in)
	for lines.Scan() {
		quiet()
		// A new voice each time takes the sound device of now: the headset may have become it only after the start.
		r, _, _ := create.Call(uintptr(unsafe.Pointer(&classVoice)), 0, 23 /* CLSCTX_ALL */, uintptr(unsafe.Pointer(&typeVoice)), uintptr(unsafe.Pointer(&v)))
		if v == 0 {
			os.Exit(int(uint32(r)))
		}
		text, english, _ := strings.Cut(lines.Text(), "\t")
		if speaksChinese() {
			text = `<lang langid="804">` + text + `</lang>` // also when the usual voice has another language
		} else {
			text = english
		}
		if r := say(text, speakAsync|speakXML); int32(r) < 0 {
			os.Exit(int(uint32(r)))
		}
	}
}

// entry reads the function table of a COM object.
func entry(object uintptr, n uintptr) uintptr {
	table := *(*uintptr)(at(object))
	return *(*uintptr)(at(table + n*unsafe.Sizeof(table)))
}

// at is a pointer to memory that is not of Go. The way through a pointer to the address says so to vet.
func at(p uintptr) unsafe.Pointer { return *(*unsafe.Pointer)(unsafe.Pointer(&p)) }
