// #172: supermux updater — the signed, elevated half of the Windows in-app update.
//
// The app (still open, in front, right after the click) copies this exe next to the downloaded MSI and starts it
// through ShellExecute "runas": Windows' one permission prompt then names "supermux updater" and our publisher,
// instead of the PowerShell the earlier helper had to elevate. Accepted, this runs elevated (its manifest says
// requireAdministrator) and does exactly what that helper did, proven on the VM:
//   1. wait for the app to exit (Windows Installer replaces its files only once they are free),
//   2. check the MSI is the one the app handed over (sha256), so nothing swapped it in the user's temp folder,
//   3. run msiexec with a progress bar only (#113: /passive /norestart INSTALLDIR=<the app's folder>) and wait,
//   4. write msiexec's exit code to the result file (the next launch says why when the update didn't take),
//   5. start the app again UNELEVATED through explorer.exe (the user's own shell starts it), whatever happened.
//
// Arguments: six tokens, each the base64 of its UTF-8 text (no quote, no space: nothing to escape on any command
// line), or "-" for an empty one (an empty argument vanishes on a Windows command line): msi, sha256 (hex),
// msiexec's argument string, app (may be empty), the app's pid, the result file.
// Exit codes are for tests only; the result file is the answer.
using System;
using System.Diagnostics;
using System.IO;
using System.Reflection;
using System.Security.Cryptography;
using System.Text;

[assembly: AssemblyTitle("supermux updater")]
[assembly: AssemblyProduct("supermux")]
[assembly: AssemblyCompany("UstaLabs")]
[assembly: AssemblyDescription("Installs a downloaded supermux update and opens supermux again")]

static class SupermuxUpdate
{
    static string Decode(string token)
    {
        if (token == "-") return "";
        return Encoding.UTF8.GetString(Convert.FromBase64String(token));
    }

    static string WindowsDir()
    {
        string root = Environment.GetEnvironmentVariable("SystemRoot");
        return string.IsNullOrEmpty(root) ? @"C:\Windows" : root.TrimEnd('\\');
    }

    static string Sha256(string path)
    {
        using (var sha = SHA256.Create())
        using (var stream = File.OpenRead(path))
        {
            var sb = new StringBuilder();
            foreach (byte b in sha.ComputeHash(stream)) sb.Append(b.ToString("X2"));
            return sb.ToString();
        }
    }

    static int Main(string[] args)
    {
        if (args.Length != 6) return 2;
        string msi, sha256, msiArgs, app, result;
        int appPid;
        try
        {
            msi = Decode(args[0]);
            sha256 = Decode(args[1]).Trim().ToUpperInvariant();
            msiArgs = Decode(args[2]);
            app = Decode(args[3]);
            appPid = int.Parse(Decode(args[4]));
            result = Decode(args[5]);
        }
        catch (Exception)
        {
            return 2;
        }

        try { Process.GetProcessById(appPid).WaitForExit(120000); } catch (Exception) { }

        string answer = "not-started";
        try
        {
            if (Sha256(msi) != sha256)
            {
                answer = "changed";
            }
            else
            {
                var info = new ProcessStartInfo(Path.Combine(WindowsDir(), @"System32\msiexec.exe"), msiArgs);
                info.UseShellExecute = false;
                using (var p = Process.Start(info))
                {
                    p.WaitForExit();
                    answer = p.ExitCode.ToString();
                }
            }
        }
        catch (Exception) { }

        try { File.WriteAllText(result, answer); } catch (Exception) { }

        if (app.Length > 0 && File.Exists(app))
        {
            try
            {
                var open = new ProcessStartInfo(Path.Combine(WindowsDir(), "explorer.exe"), "\"" + app + "\"");
                open.UseShellExecute = false;
                Process.Start(open);
            }
            catch (Exception) { }
        }
        return answer == "0" ? 0 : 1;
    }
}
