<#
.SYNOPSIS
    Drives a sandbox IDE window for manual checks (screenshots, clicks, keys) from a script.

.DESCRIPTION
    Coordinates are physical screen pixels. Screenshots are saved at half size, so a point (x, y) in a screenshot is
    (origin.x + 2x, origin.y + 2y) on screen; the shot prints the window origin. Every action first brings the window
    whose title STARTS with -Title to the front and stops (exit 3, "NOT IN FRONT") if Windows refuses: a click at fixed
    coordinates must never land in whatever window the user is working in.

.EXAMPLE
    ./scripts/ui-check.ps1 -Action windows
    ./scripts/ui-check.ps1 -Action shot -Title demo-repo -Out $env:TEMP\s1.png
    ./scripts/ui-check.ps1 -Action click -Title demo-repo -X 2296 -Y 162
    ./scripts/ui-check.ps1 -Action rclick -Title demo-repo -X 900 -Y 500   # right-click, e.g. the editor menu
    ./scripts/ui-check.ps1 -Action key -Title demo-repo -Keys "{END}{ENTER}int note = 1;"
    ./scripts/ui-check.ps1 -Action drag -Title demo-repo -X 1834 -Y 900 -X2 1000 -Y2 900   # e.g. widen a tool window
    ./scripts/ui-check.ps1 -Action hover -Title demo-repo -X 120 -Y 640 -Out $env:TEMP\tip.png   # a tooltip, then a shot
#>
param(
    [string]$Action = 'shot',        # shot | click | rclick | dblclick | drag | hover | key | windows | type
    [int]$X = 0, [int]$Y = 0,        # physical screen pixels
    [int]$X2 = 0, [int]$Y2 = 0,      # where a drag ends
    [string]$Out = '',
    [string]$Title = 'demo-repo',
    [string]$Keys = ''
)
Add-Type -AssemblyName System.Windows.Forms, System.Drawing
Add-Type @'
using System;
using System.Runtime.InteropServices;
using System.Text;
public static class W {
    [DllImport("user32.dll")] public static extern bool SetProcessDPIAware();
    [DllImport("user32.dll")] public static extern bool SetCursorPos(int x, int y);
    [DllImport("user32.dll")] public static extern void mouse_event(int f, int x, int y, int d, int e);
    [DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr h);
    [DllImport("user32.dll")] public static extern void keybd_event(byte k, byte s, int f, int e);
    [DllImport("user32.dll")] public static extern IntPtr GetForegroundWindow();
    [DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr h, IntPtr p);
    [DllImport("kernel32.dll")] public static extern uint GetCurrentThreadId();
    [DllImport("user32.dll")] public static extern bool AttachThreadInput(uint a, uint b, bool f);
    [DllImport("user32.dll")] public static extern bool BringWindowToTop(IntPtr h);
    public static bool Front(IntPtr h) {
        if (GetForegroundWindow() == h) return true;
        uint fg = GetWindowThreadProcessId(GetForegroundWindow(), IntPtr.Zero), me = GetCurrentThreadId();
        AttachThreadInput(me, fg, true);
        keybd_event(0x12, 0, 0, 0); keybd_event(0x12, 0, 2, 0);
        ShowWindow(h, 9); BringWindowToTop(h); SetForegroundWindow(h);
        AttachThreadInput(me, fg, false);
        System.Threading.Thread.Sleep(500);
        return GetForegroundWindow() == h;
    }
    [DllImport("user32.dll")] public static extern bool ShowWindow(IntPtr h, int c);
    [DllImport("user32.dll")] public static extern bool GetWindowRect(IntPtr h, out RECT r);
    [DllImport("user32.dll")] public static extern bool EnumWindows(EnumProc p, IntPtr l);
    [DllImport("user32.dll")] public static extern int GetWindowText(IntPtr h, StringBuilder s, int n);
    [DllImport("user32.dll")] public static extern bool IsWindowVisible(IntPtr h);
    public delegate bool EnumProc(IntPtr h, IntPtr l);
    [StructLayout(LayoutKind.Sequential)] public struct RECT { public int L, T, R, B; }
}
'@
[W]::SetProcessDPIAware() | Out-Null

function Find-Window([string]$t) {
    $script:found = $null
    [W]::EnumWindows({ param($h, $l)
        if ([W]::IsWindowVisible($h)) {
            $sb = New-Object Text.StringBuilder 512; [W]::GetWindowText($h, $sb, 512) | Out-Null
            if ($sb.ToString() -like "$t*") { $script:found = $h; return $false }
        }
        return $true }, [IntPtr]::Zero) | Out-Null
    return $script:found
}

switch ($Action) {
    'windows' {
        $script:list = New-Object Collections.Generic.List[string]
        [W]::EnumWindows({ param($h, $l)
            if ([W]::IsWindowVisible($h)) { $sb = New-Object Text.StringBuilder 512; [W]::GetWindowText($h, $sb, 512) | Out-Null; if ($sb.Length -gt 0) { $r = New-Object W+RECT; [W]::GetWindowRect($h, [ref]$r) | Out-Null; $script:list.Add("$($sb.ToString()) | $($r.L),$($r.T),$($r.R),$($r.B)") } }
            return $true }, [IntPtr]::Zero) | Out-Null
        $script:list
    }
    'shot' {
        $h = Find-Window $Title
        if ($h) { if (-not [W]::Front($h)) { Write-Output 'NOT IN FRONT: no screenshot taken'; exit 3 } }
        $r = New-Object W+RECT
        if ($h) { [W]::GetWindowRect($h, [ref]$r) | Out-Null } else { $b = [Windows.Forms.Screen]::PrimaryScreen.Bounds; $r.L = 0; $r.T = 0; $r.R = $b.Width; $r.B = $b.Height }
        $w = $r.R - $r.L; $hgt = $r.B - $r.T
        $bmp = New-Object Drawing.Bitmap $w, $hgt
        $g = [Drawing.Graphics]::FromImage($bmp); $g.CopyFromScreen($r.L, $r.T, 0, 0, $bmp.Size)
        $half = New-Object Drawing.Bitmap ([int]($w / 2)), ([int]($hgt / 2))
        $g2 = [Drawing.Graphics]::FromImage($half); $g2.InterpolationMode = 'HighQualityBicubic'; $g2.DrawImage($bmp, 0, 0, $half.Width, $half.Height)
        $half.Save($Out, [Drawing.Imaging.ImageFormat]::Png)
        Write-Output "window origin $($r.L),$($r.T) size $w x $hgt; saved half-size $Out"
    }
    'click' { $h = Find-Window $Title; if (-not $h -or -not [W]::Front($h)) { Write-Output 'NOT IN FRONT: no click'; exit 3 }; [W]::SetCursorPos($X, $Y) | Out-Null; Start-Sleep -Milliseconds 100; [W]::mouse_event(2, 0, 0, 0, 0); [W]::mouse_event(4, 0, 0, 0, 0) }
    'rclick' { $h = Find-Window $Title; if (-not $h -or -not [W]::Front($h)) { Write-Output 'NOT IN FRONT: no click'; exit 3 }; [W]::SetCursorPos($X, $Y) | Out-Null; Start-Sleep -Milliseconds 100; [W]::mouse_event(8, 0, 0, 0, 0); [W]::mouse_event(16, 0, 0, 0, 0) }
    'dblclick' { $h = Find-Window $Title; if (-not $h -or -not [W]::Front($h)) { Write-Output 'NOT IN FRONT: no click'; exit 3 }; [W]::SetCursorPos($X, $Y) | Out-Null; Start-Sleep -Milliseconds 100; 1..2 | ForEach-Object { [W]::mouse_event(2, 0, 0, 0, 0); [W]::mouse_event(4, 0, 0, 0, 0); Start-Sleep -Milliseconds 60 } }
    'drag' {
        $h = Find-Window $Title; if (-not $h -or -not [W]::Front($h)) { Write-Output 'NOT IN FRONT: no drag'; exit 3 }
        [W]::SetCursorPos($X, $Y) | Out-Null; Start-Sleep -Milliseconds 150; [W]::mouse_event(2, 0, 0, 0, 0)
        # In steps, so the IDE sees the mouse move while the button is down
        1..20 | ForEach-Object { [W]::SetCursorPos([int]($X + ($X2 - $X) * $_ / 20), [int]($Y + ($Y2 - $Y) * $_ / 20)) | Out-Null; Start-Sleep -Milliseconds 25 }
        Start-Sleep -Milliseconds 150; [W]::mouse_event(4, 0, 0, 0, 0)
    }
    'hover' {
        # A Swing tooltip appears only after the mouse MOVES onto the spot and rests there, with no click
        $h = Find-Window $Title; if (-not $h -or -not [W]::Front($h)) { Write-Output 'NOT IN FRONT: no hover'; exit 3 }
        [W]::SetCursorPos($X - 12, $Y - 12) | Out-Null; Start-Sleep -Milliseconds 300
        [W]::SetCursorPos($X, $Y) | Out-Null; Start-Sleep -Milliseconds 2500
        if ($Out) {
            $r = New-Object W+RECT; [W]::GetWindowRect($h, [ref]$r) | Out-Null
            $w = $r.R - $r.L; $hgt = $r.B - $r.T
            $bmp = New-Object Drawing.Bitmap $w, $hgt
            $g = [Drawing.Graphics]::FromImage($bmp); $g.CopyFromScreen($r.L, $r.T, 0, 0, $bmp.Size)
            $half = New-Object Drawing.Bitmap ([int]($w / 2)), ([int]($hgt / 2))
            $g2 = [Drawing.Graphics]::FromImage($half); $g2.InterpolationMode = 'HighQualityBicubic'; $g2.DrawImage($bmp, 0, 0, $half.Width, $half.Height)
            $half.Save($Out, [Drawing.Imaging.ImageFormat]::Png)
            Write-Output "window origin $($r.L),$($r.T); saved half-size $Out"
        }
    }
    'key' {
        $h = Find-Window $Title
        if (-not $h -or -not [W]::Front($h)) { Write-Output 'NOT IN FRONT: keys not sent'; exit 3 }
        [Windows.Forms.SendKeys]::SendWait($Keys)
    }
}
