// A small OpenVR client and a process watcher for the rights test.
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading;
public static class Probe {
    [DllImport("kernel32.dll", SetLastError = true, CharSet = CharSet.Unicode)] static extern IntPtr LoadLibraryW(string file);
    [DllImport("kernel32.dll")] static extern IntPtr GetProcAddress(IntPtr dll, string name);
    [DllImport("kernel32.dll", SetLastError = true)] static extern IntPtr OpenProcess(int rights, bool inherit, int pid);
    [DllImport("kernel32.dll")] static extern bool CloseHandle(IntPtr h);
    [DllImport("kernel32.dll")] static extern int WaitForSingleObject(IntPtr h, int ms);
    [DllImport("kernel32.dll")] static extern bool GetExitCodeProcess(IntPtr h, out int code);
    [DllImport("advapi32.dll", SetLastError = true)] static extern bool OpenProcessToken(IntPtr p, int rights, out IntPtr token);
    [DllImport("advapi32.dll", SetLastError = true)] static extern bool GetTokenInformation(IntPtr t, int field, IntPtr value, int len, out int got);
    [DllImport("kernel32.dll", SetLastError = true)] static extern IntPtr CreateToolhelp32Snapshot(int flags, int pid);
    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)] struct Entry {
        public int size, usage, pid; public IntPtr heap; public int module, threads, parent, prio, flags;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 260)] public string name;
    }
    [DllImport("kernel32.dll", CharSet = CharSet.Unicode)] static extern bool Process32FirstW(IntPtr s, ref Entry e);
    [DllImport("kernel32.dll", CharSet = CharSet.Unicode)] static extern bool Process32NextW(IntPtr s, ref Entry e);
    [UnmanagedFunctionPointer(CallingConvention.Cdecl)] delegate IntPtr InitFn(ref int error, int type);
    [UnmanagedFunctionPointer(CallingConvention.Cdecl)] delegate void EndFn();

    public static string Rights(IntPtr process) {
        IntPtr t;
        if (!OpenProcessToken(process, 8, out t)) return "token:" + Marshal.GetLastWin32Error();
        IntPtr b = Marshal.AllocHGlobal(256);
        try {
            int n;
            string s = "elevated=" + (GetTokenInformation(t, 20, b, 4, out n) ? Marshal.ReadInt32(b) : -1);
            s += " type=" + (GetTokenInformation(t, 18, b, 4, out n) ? Marshal.ReadInt32(b) : -1);
            if (GetTokenInformation(t, 25, b, 256, out n)) {
                IntPtr sid = Marshal.ReadIntPtr(b);
                s += " level=" + Marshal.ReadInt32(sid, 8 + 4 * (Marshal.ReadByte(sid, 1) - 1));
            }
            return s;
        } finally { Marshal.FreeHGlobal(b); CloseHandle(t); }
    }
    static string Now() { return DateTime.UtcNow.ToString("HH:mm:ss.fff"); }
    static void Say(string file, string line) {
        for (int i = 0; i < 20; i++) try { File.AppendAllText(file, Now() + " " + line + "\r\n"); return; } catch (IOException) { Thread.Sleep(10); }
    }
    static int Once(int type, int hold, string log) {
        IntPtr dll = LoadLibraryW(@"C:\SteamVR\bin\win64\openvr_api.dll");
        if (dll == IntPtr.Zero) return 9000 + Marshal.GetLastWin32Error();
        var init = (InitFn)Marshal.GetDelegateForFunctionPointer(GetProcAddress(dll, "VR_InitInternal"), typeof(InitFn));
        var end = (EndFn)Marshal.GetDelegateForFunctionPointer(GetProcAddress(dll, "VR_ShutdownInternal"), typeof(EndFn));
        int code = 0;
        init(ref code, type);
        if (code == 0) { Thread.Sleep(hold); }
        end();
        return code;
    }
    // The command that the dashboard of SteamVR gives after its start: start the programs of the list (IVRControlPanel_006, function 9).
    // The dashboard itself cannot run on a machine without a graphics card.
    [UnmanagedFunctionPointer(CallingConvention.Cdecl)] delegate IntPtr PanelFn();
    [UnmanagedFunctionPointer(CallingConvention.Cdecl)] delegate void StartListFn(IntPtr self);
    static int StartList() {
        IntPtr dll = LoadLibraryW(@"C:\SteamVR\bin\win64\openvr_api.dll");
        var init = (InitFn)Marshal.GetDelegateForFunctionPointer(GetProcAddress(dll, "VR_InitInternal"), typeof(InitFn));
        int code = 0; init(ref code, 3);
        if (code != 0) return code;
        IntPtr panel = ((PanelFn)Marshal.GetDelegateForFunctionPointer(GetProcAddress(dll, "VRControlPanel"), typeof(PanelFn)))();
        if (panel == IntPtr.Zero) return 9999;
        IntPtr f = Marshal.ReadIntPtr(Marshal.ReadIntPtr(panel), 9 * 8);
        ((StartListFn)Marshal.GetDelegateForFunctionPointer(f, typeof(StartListFn)))(panel);
        Thread.Sleep(3000);
        ((EndFn)Marshal.GetDelegateForFunctionPointer(GetProcAddress(dll, "VR_ShutdownInternal"), typeof(EndFn)))();
        return 0;
    }
    // Every start is a new process, as a game is.
    static void Loop(string label, int type, int count, int every, int hold, string log, int limit) {
        string self = Process.GetCurrentProcess().MainModule.FileName;
        Say(log, label + " " + Rights(Process.GetCurrentProcess().Handle));
        for (int i = 1; i <= count; i++) {
            var clock = Stopwatch.StartNew();
            var p = Process.Start(new ProcessStartInfo(self, "once " + type + " " + hold + " " + log) { UseShellExecute = false, CreateNoWindow = true });
            string result = "HANGS";
            if (p.WaitForExit(limit)) result = "code " + p.ExitCode; else p.Kill();
            Say(log, label + " start " + i + ": " + result + " after " + (clock.ElapsedMilliseconds - (result == "code 0" ? hold : 0)) + " ms");
            Thread.Sleep(every);
        }
        Say(log, label + " done");
    }
    // For the app the driver is gone for a moment: another number of the session (shared.h, byte 16), then the old one again.
    static int Flap(int ms) {
        using (var m = System.IO.MemoryMappedFiles.MemoryMappedFile.OpenExisting(@"Local\overlap-driver"))
        using (var v = m.CreateViewAccessor(0, 24)) {
            long s = v.ReadInt64(16); v.Write(16, s + 1); Thread.Sleep(ms); v.Write(16, s);
        }
        return 0;
    }
    [DllImport("kernel32.dll")] static extern bool QueryProcessCycleTime(IntPtr p, out ulong cycles);
    // Looks from outside, every ten milliseconds and before all others: which session the driver tells, and if the app gets the
    // processor at all. An app whose cycles stand still cannot look at anything.
    static void Pace(string log, int pid, int ms) {
        Process.GetCurrentProcess().PriorityClass = ProcessPriorityClass.High; Thread.CurrentThread.Priority = ThreadPriority.Highest;
        IntPtr p = OpenProcess(0x1000, false, pid);
        using (var m = System.IO.MemoryMappedFiles.MemoryMappedFile.OpenExisting(@"Local\overlap-driver"))
        using (var v = m.CreateViewAccessor(0, 24)) {
            var clock = Stopwatch.StartNew(); DateTime start = DateTime.UtcNow;
            Say(log, "pace begin");
            Func<double, string> at = t => start.AddMilliseconds(t).ToString("HH:mm:ss.fff");
            long session = v.ReadInt64(16), first = session; ulong c, was; QueryProcessCycleTime(p, out was);
            double moved = 0, last = 0, own = 0, changed = -1; var still = new List<double[]>(); ulong begin = was;
            while (clock.ElapsedMilliseconds < ms) {
                double t = clock.Elapsed.TotalMilliseconds; own = Math.Max(own, t - last); last = t;
                long s = v.ReadInt64(16);
                if (s != session) {
                    if (s != first) { changed = t; Say(log, "pace " + at(t) + " the driver tells another session"); }
                    else Say(log, "pace " + at(t) + " the old one again, after " + (t - changed).ToString("0") + " ms");
                    session = s;
                }
                QueryProcessCycleTime(p, out c);
                if (c != was) { if (t - moved > 200) still.Add(new[] { moved, t }); was = c; moved = t; }
                Thread.Sleep(10);
            }
            foreach (var g in still) Say(log, "pace the app did not run from " + at(g[0]) + " to " + at(g[1]) + ", " + (g[1] - g[0]).ToString("0") + " ms");
            Say(log, "pace end: " + still.Count + " gaps over 200 ms, " + ((was - begin) / 1000000) + " million cycles, own longest gap " + own.ToString("0") + " ms");
        }
    }
    [UnmanagedFunctionPointer(CallingConvention.Cdecl, CharSet = CharSet.Ansi)] delegate IntPtr GetFn(string name, ref int error);
    [UnmanagedFunctionPointer(CallingConvention.StdCall, CharSet = CharSet.Ansi)] delegate int FindFn(string key, out ulong handle);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] delegate uint PidFn(ulong handle);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] [return: MarshalAs(UnmanagedType.I1)] delegate bool ActiveFn(ulong handle);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)] [return: MarshalAs(UnmanagedType.I1)] delegate bool ShownFn();
    [UnmanagedFunctionPointer(CallingConvention.StdCall, CharSet = CharSet.Ansi)] delegate void ShowFn(string key);
    // Another program asks SteamVR for the panel with this key, whose process it is, and opens it (IVROverlay_027).
    [UnmanagedFunctionPointer(CallingConvention.StdCall, CharSet = CharSet.Ansi)] delegate int AutoFn(string key, [MarshalAs(UnmanagedType.I1)] bool on);
    static void Card(string log, string key, string auto) {
        IntPtr dll = LoadLibraryW(@"C:\SteamVR\bin\win64\openvr_api.dll"); int code = 0;
        ((InitFn)Marshal.GetDelegateForFunctionPointer(GetProcAddress(dll, "VR_InitInternal"), typeof(InitFn)))(ref code, 2);
        if (code != 0) { Say(log, "card end: SteamVR does not answer: " + code); return; }
        IntPtr table = ((GetFn)Marshal.GetDelegateForFunctionPointer(GetProcAddress(dll, "VR_GetGenericInterface"), typeof(GetFn)))("FnTable:IVROverlay_027", ref code);
        Func<int, Type, Delegate> fn = (i, t) => Marshal.GetDelegateForFunctionPointer(Marshal.ReadIntPtr(table, i * 8), t);
        ulong handle; int found = ((FindFn)fn(0, typeof(FindFn)))(key, out handle);
        if (found != 0) Say(log, "card not in SteamVR: " + found);
        else {
            Say(log, "card in SteamVR, of process " + ((PidFn)fn(9, typeof(PidFn)))(handle));
            if (auto != null) {
                IntPtr apps = ((GetFn)Marshal.GetDelegateForFunctionPointer(GetProcAddress(dll, "VR_GetGenericInterface"), typeof(GetFn)))("FnTable:IVRApplications_007", ref code);
                int set = ((AutoFn)Marshal.GetDelegateForFunctionPointer(Marshal.ReadIntPtr(apps, 17 * 8), typeof(AutoFn)))(key.Replace(".panel", ""), auto == "on");
                Say(log, "card start with SteamVR " + auto + ": " + set);
                goto done;
            }
            ((ShowFn)fn(70, typeof(ShowFn)))(key);
            bool shown = false, active = false; var clock = Stopwatch.StartNew();
            while (clock.ElapsedMilliseconds < 8000) { shown = ((ShownFn)fn(66, typeof(ShownFn)))(); active = ((ActiveFn)fn(67, typeof(ActiveFn)))(handle); if (shown && active) break; Thread.Sleep(50); }
            Say(log, "card dashboard " + shown + ", our panel in front " + active);
        }
        done:
        ((EndFn)Marshal.GetDelegateForFunctionPointer(GetProcAddress(dll, "VR_ShutdownInternal"), typeof(EndFn)))();
        Say(log, "card end");
    }
    static void Watch(string log) {
        var seen = new Dictionary<int, IntPtr>(); var names = new Dictionary<int, string>();
        for (;;) {
            IntPtr s = CreateToolhelp32Snapshot(2, 0);
            var e = new Entry(); e.size = Marshal.SizeOf(typeof(Entry));
            var now = new HashSet<int>();
            for (bool ok = Process32FirstW(s, ref e); ok; ok = Process32NextW(s, ref e)) {
                string n = e.name.ToLowerInvariant();
                if (!(n.StartsWith("vr") || n.StartsWith("steam") || n.StartsWith("overlap") || n.StartsWith("game") || n.StartsWith("werfault") || n.StartsWith("consent"))) continue;
                now.Add(e.pid);
                if (seen.ContainsKey(e.pid)) continue;
                IntPtr p = OpenProcess(0x101000, false, e.pid);
                seen[e.pid] = p; names[e.pid] = e.name;
                string parent = "?"; try { parent = Process.GetProcessById(e.parent).ProcessName; } catch { }
                if (n.StartsWith("game")) continue; // our own starts have their own log
                Say(log, "+ " + e.name + " " + e.pid + " from " + parent + " " + e.parent + " " + (p == IntPtr.Zero ? "closed" : Rights(p)));
            }
            CloseHandle(s);
            foreach (int pid in new List<int>(seen.Keys)) if (!now.Contains(pid)) {
                int code = 0; if (seen[pid] != IntPtr.Zero) { GetExitCodeProcess(seen[pid], out code); CloseHandle(seen[pid]); }
                if (!names[pid].ToLowerInvariant().StartsWith("game")) Say(log, "- " + names[pid] + " " + pid + " exit " + code);
                seen.Remove(pid);
            }
            Thread.Sleep(100);
        }
    }
    public static int Main(string[] a) {
        if (a[0] == "once") return Once(int.Parse(a[1]), int.Parse(a[2]), a[3]);
        if (a[0] == "loop") { Loop(a[1], int.Parse(a[2]), int.Parse(a[3]), int.Parse(a[4]), int.Parse(a[5]), a[6], a.Length > 7 ? int.Parse(a[7]) : 400000); return 0; }
        if (a[0] == "list") { int c = StartList(); Say(a[1], "list " + c); return c; }
        if (a[0] == "flap") { string r; try { r = "flap " + Flap(a.Length > 2 ? int.Parse(a[2]) : 1500); } catch (Exception e) { r = e.Message; } Say(a[1], r); return 0; }
        if (a[0] == "pace") { try { Pace(a[1], int.Parse(a[2]), int.Parse(a[3])); } catch (Exception e) { Say(a[1], "pace end: " + e); } return 0; }
        if (a[0] == "card") { try { Card(a[1], a[2], a.Length > 3 ? a[3] : null); } catch (Exception e) { Say(a[1], "card end: " + e); } return 0; }
        if (a[0] == "watch") { Watch(a[1]); return 0; }
        if (a[0] == "rights") { Say(a[1], a[2] + " " + Rights(Process.GetCurrentProcess().Handle)); return 0; }
        return 1;
    }
}
