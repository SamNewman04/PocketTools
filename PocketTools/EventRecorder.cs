using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Text;
using System.Threading.Tasks;
using Windows.ApplicationModel.Background;
using Windows.Devices.Power;
using Windows.Networking.Connectivity;
using Windows.Security.ExchangeActiveSyncProvisioning;
using Windows.Storage;
using Windows.System;
using Windows.System.Power;
using Windows.System.Profile;

namespace PocketTools
{
    /// <summary>
    /// System Event Recorder: writes what the phone is doing to a text file.
    /// While the app is open it listens directly. While it is closed, Windows wakes it
    /// for a moment when something happens, and every 15 minutes for a snapshot.
    /// </summary>
    internal static class EventRecorder
    {
        private const long MaxFileBytes = 512 * 1024; // then the log rolls over; one older file is kept
        private const string TaskPrefix = "SER.";
        private const string SnapshotTask = TaskPrefix + "Snapshot";

        private static readonly object gate = new object();
        private static bool listening;

        /// <summary>Raised after every new line. May arrive on a background thread.</summary>
        public static event Action Changed;

        private static string CurrentPath
        {
            get { return Path.Combine(ApplicationData.Current.LocalFolder.Path, "events.log"); }
        }

        private static string OlderPath
        {
            get { return Path.Combine(ApplicationData.Current.LocalFolder.Path, "events-older.log"); }
        }

        public static bool IsOn
        {
            get { return (GetSetting("on") as bool?) == true; }
        }

        // ---------- Start and stop ----------

        /// <summary>Turns recording on. Returns false if Windows won't let it run in the background.</summary>
        public static async Task<bool> StartAsync()
        {
            SetSetting("on", true);
            SetSetting("lastSeen", null);
            foreach (string state in new[] { "BATTERY", "POWER", "NETWORK" }) { SetSetting("last." + state, null); }

            Write("RECORDER", "started");
            Write("PHONE", DescribePhone());
            bool background = await RegisterTasksAsync();
            Listen();
            CheckStates();
            await SnapshotAsync();
            return background;
        }

        public static void Stop()
        {
            Write("RECORDER", "stopped");
            SetSetting("on", false);
            StopListening();
            UnregisterTasks();
        }

        /// <summary>Call when the app opens or comes back to the screen.</summary>
        public static void AppShown(string what)
        {
            if (!IsOn) { return; }
            CheckForRestart();
            Write("APP", what);
            Listen();
            CheckStates();
        }

        public static void Note(string category, string text)
        {
            if (IsOn) { Write(category, text); }
        }

        // ---------- Background ----------

        public static async Task HandleBackgroundAsync(string taskName)
        {
            if (!IsOn) { return; }
            CheckForRestart();

            if (taskName == TaskPrefix + "UserPresent") { Write("SCREEN", "phone in use"); }
            else if (taskName == TaskPrefix + "UserAway") { Write("SCREEN", "locked or idle"); }
            else if (taskName == TaskPrefix + "TimeZoneChange") { Write("CLOCK", "time zone changed"); }

            CheckStates();
            if (taskName == SnapshotTask) { await SnapshotAsync(); }
        }

        private static async Task<bool> RegisterTasksAsync()
        {
            UnregisterTasks();

            BackgroundExecutionManager.RemoveAccess();
            BackgroundAccessStatus access = await BackgroundExecutionManager.RequestAccessAsync();
            if (access == BackgroundAccessStatus.DeniedByUser
                || access == BackgroundAccessStatus.DeniedBySystemPolicy
                || access == BackgroundAccessStatus.Unspecified)
            {
                Write("RECORDER", "background recording not allowed (" + access + ")");
                return false;
            }

            bool all = Register(SnapshotTask, new TimeTrigger(15, false));
            foreach (SystemTriggerType type in new[]
            {
                SystemTriggerType.UserPresent,
                SystemTriggerType.UserAway,
                SystemTriggerType.NetworkStateChange,
                SystemTriggerType.PowerStateChange,
                SystemTriggerType.TimeZoneChange
            })
            {
                all &= Register(TaskPrefix + type, new SystemTrigger(type, false));
            }
            return all;
        }

        private static bool Register(string name, IBackgroundTrigger trigger)
        {
            try
            {
                // No TaskEntryPoint, so Windows calls App.OnBackgroundActivated in this same app.
                var builder = new BackgroundTaskBuilder { Name = name };
                builder.SetTrigger(trigger);
                builder.Register();
                return true;
            }
            catch (Exception ex)
            {
                Write("RECORDER", "can't watch " + name + " in the background: " + ex.Message);
                return false;
            }
        }

        private static void UnregisterTasks()
        {
            foreach (IBackgroundTaskRegistration task in BackgroundTaskRegistration.AllTasks.Values.ToList())
            {
                if (task.Name.StartsWith(TaskPrefix, StringComparison.Ordinal)) { task.Unregister(true); }
            }
        }

        // ---------- Live events while the app is open ----------

        private static void Listen()
        {
            if (listening) { return; }
            listening = true;
            Battery.AggregateBattery.ReportUpdated += OnBattery;
            PowerManager.PowerSupplyStatusChanged += OnPower;
            PowerManager.EnergySaverStatusChanged += OnPower;
            NetworkInformation.NetworkStatusChanged += OnNetwork;
        }

        private static void StopListening()
        {
            if (!listening) { return; }
            listening = false;
            Battery.AggregateBattery.ReportUpdated -= OnBattery;
            PowerManager.PowerSupplyStatusChanged -= OnPower;
            PowerManager.EnergySaverStatusChanged -= OnPower;
            NetworkInformation.NetworkStatusChanged -= OnNetwork;
        }

        private static void OnBattery(Battery sender, object args) { CheckStates(); }
        private static void OnPower(object sender, object args) { CheckStates(); }
        private static void OnNetwork(object sender) { CheckStates(); }

        // ---------- What gets recorded ----------

        private static void CheckStates()
        {
            if (!IsOn) { return; }
            WriteIfChanged("BATTERY", DescribeBattery);
            WriteIfChanged("POWER", DescribePower);
            WriteIfChanged("NETWORK", DescribeNetwork);
        }

        private static async Task SnapshotAsync()
        {
            string free = "unknown";
            try
            {
                var wanted = new[] { "System.FreeSpace" };
                IDictionary<string, object> found =
                    await ApplicationData.Current.LocalFolder.Properties.RetrievePropertiesAsync(wanted);
                free = ((ulong)found["System.FreeSpace"] / 1048576) + " MB";
            }
            catch (Exception) { /* leave it as unknown */ }

            TimeSpan up = Uptime();
            Write("SNAPSHOT", Try(DescribeBattery) + "; " + Try(DescribeNetwork)
                + "; storage free " + free
                + "; app memory " + (MemoryManager.AppMemoryUsage / 1048576) + " of " + (MemoryManager.AppMemoryUsageLimit / 1048576) + " MB"
                + "; up " + (int)up.TotalHours + "h " + up.Minutes + "m");
        }

        /// <summary>If the phone started up after the last thing we wrote, it must have restarted in between.</summary>
        private static void CheckForRestart()
        {
            long? lastSeen = GetSetting("lastSeen") as long?;
            if (lastSeen == null) { return; }

            DateTime last = new DateTime(lastSeen.Value, DateTimeKind.Utc);
            DateTime started = DateTime.UtcNow - Uptime();
            if (started > last.AddSeconds(10))
            {
                Write("RESTART", "phone started about " + started.ToLocalTime().ToString("yyyy-MM-dd HH:mm:ss")
                    + "; last event before that was " + last.ToLocalTime().ToString("yyyy-MM-dd HH:mm:ss"));
            }
        }

        private static TimeSpan Uptime()
        {
            return TimeSpan.FromMilliseconds(unchecked((uint)Environment.TickCount));
        }

        private static string DescribePhone()
        {
            return Try(() =>
            {
                var device = new EasClientDeviceInformation();
                ulong v = ulong.Parse(AnalyticsInfo.VersionInfo.DeviceFamilyVersion);
                return device.SystemManufacturer + " " + device.SystemProductName
                    + ", Windows " + ((v >> 48) & 0xFFFF) + "." + ((v >> 32) & 0xFFFF) + "." + ((v >> 16) & 0xFFFF) + "." + (v & 0xFFFF)
                    + ", firmware " + device.SystemFirmwareVersion;
            });
        }

        private static string DescribeBattery()
        {
            return PowerManager.RemainingChargePercent + "%, " + PowerManager.BatteryStatus.ToString().ToLowerInvariant();
        }

        private static string DescribePower()
        {
            string charger =
                PowerManager.PowerSupplyStatus == PowerSupplyStatus.NotPresent ? "charger unplugged" :
                PowerManager.PowerSupplyStatus == PowerSupplyStatus.Inadequate ? "weak charger connected" :
                "charger connected";
            return charger + (PowerManager.EnergySaverStatus == EnergySaverStatus.On ? ", battery saver on" : ", battery saver off");
        }

        private static string DescribeNetwork()
        {
            ConnectionProfile profile = NetworkInformation.GetInternetConnectionProfile();
            if (profile == null) { return "offline"; }

            // The network's name is left out on purpose, so a log is safer to share.
            string kind = profile.IsWlanConnectionProfile ? "wifi" : profile.IsWwanConnectionProfile ? "mobile data" : "other connection";
            NetworkConnectivityLevel level = profile.GetNetworkConnectivityLevel();
            return kind + (level == NetworkConnectivityLevel.InternetAccess ? ", internet working" : ", no internet (" + level + ")");
        }

        private static string Try(Func<string> read)
        {
            try { return read(); } catch (Exception ex) { return "unavailable (" + ex.GetType().Name + ")"; }
        }

        // ---------- The log file ----------

        private static void WriteIfChanged(string category, Func<string> read)
        {
            string now = Try(read);
            lock (gate)
            {
                if (now == GetSetting("last." + category) as string) { return; }
                SetSetting("last." + category, now);
            }
            Write(category, now);
        }

        private static void Write(string category, string text)
        {
            DateTime time = DateTime.Now;
            string line = time.ToString("yyyy-MM-dd HH:mm:ss") + "  " + category.PadRight(9) + " " + text.Replace("\r", " ").Replace("\n", " ") + "\r\n";
            try
            {
                lock (gate)
                {
                    var file = new FileInfo(CurrentPath);
                    if (file.Exists && file.Length > MaxFileBytes)
                    {
                        if (File.Exists(OlderPath)) { File.Delete(OlderPath); }
                        File.Move(CurrentPath, OlderPath);
                    }
                    File.AppendAllText(CurrentPath, line);
                    SetSetting("lastSeen", time.ToUniversalTime().Ticks);
                }
            }
            catch (IOException) { return; } // storage full or busy: a recorder must never crash the app

            Action changed = Changed;
            if (changed != null) { changed(); }
        }

        /// <summary>The most recent lines, newest first.</summary>
        public static string ReadRecent(int count)
        {
            lock (gate)
            {
                if (!File.Exists(CurrentPath)) { return ""; }
                return string.Join("\n", File.ReadAllLines(CurrentPath).Reverse().Take(count));
            }
        }

        public static string ReadAll()
        {
            lock (gate)
            {
                var all = new StringBuilder();
                if (File.Exists(OlderPath)) { all.Append(File.ReadAllText(OlderPath)); }
                if (File.Exists(CurrentPath)) { all.Append(File.ReadAllText(CurrentPath)); }
                return all.ToString();
            }
        }

        public static void Clear()
        {
            lock (gate)
            {
                if (File.Exists(OlderPath)) { File.Delete(OlderPath); }
                if (File.Exists(CurrentPath)) { File.Delete(CurrentPath); }
            }
            Note("RECORDER", "log cleared");
        }

        private static object GetSetting(string name)
        {
            object value;
            ApplicationData.Current.LocalSettings.Values.TryGetValue("recorder." + name, out value);
            return value;
        }

        private static void SetSetting(string name, object value)
        {
            if (value == null) { ApplicationData.Current.LocalSettings.Values.Remove("recorder." + name); }
            else { ApplicationData.Current.LocalSettings.Values["recorder." + name] = value; }
        }
    }
}
