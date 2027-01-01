using System;
using System.Collections.Generic;
using Windows.ApplicationModel;
using Windows.Devices.Lights;
using Windows.Devices.Power;
using Windows.Devices.Sensors;
using Windows.Graphics.Display;
using Windows.Security.ExchangeActiveSyncProvisioning;
using Windows.Storage;
using Windows.Storage.Pickers;
using Windows.System;
using Windows.System.Display;
using Windows.System.Profile;
using Windows.UI;
using Windows.UI.Core;
using Windows.UI.Xaml;
using Windows.UI.Xaml.Controls;
using Windows.UI.Xaml.Media;

namespace PocketTools
{
    public sealed partial class MainPage : Page
    {
        private const int LevelTab = 1;
        private const int PhoneTab = 2;
        private const int RecorderTab = 3;

        private readonly SolidColorBrush tiltedBrush = new SolidColorBrush(Color.FromArgb(255, 23, 162, 166));
        private readonly SolidColorBrush levelBrush = new SolidColorBrush(Color.FromArgb(255, 96, 200, 80));
        private readonly DisplayRequest keepScreenOn = new DisplayRequest();
        private readonly Accelerometer accelerometer = Accelerometer.GetDefault();

        private Lamp lamp;
        private bool levelRunning;
        private bool settingSwitch;

        public MainPage()
        {
            this.InitializeComponent();
            DisplayInformation.AutoRotationPreferences = DisplayOrientations.Portrait;

            // Let go of the flash and the sensor whenever the app leaves the screen.
            Application.Current.Suspending += OnSuspending;
            Application.Current.Resuming += OnResuming;
            EventRecorder.Changed += OnRecorderChanged;
        }

        private void OnSuspending(object sender, SuspendingEventArgs e)
        {
            TurnTorchOff();
            StopLevel();
        }

        private void OnResuming(object sender, object e)
        {
            ShowCurrentTab();
        }

        private void Tabs_SelectionChanged(object sender, SelectionChangedEventArgs e)
        {
            ShowCurrentTab();
        }

        private void ShowCurrentTab()
        {
            if (Tabs == null) { return; } // can fire while the page is still loading
            if (Tabs.SelectedIndex == LevelTab) { StartLevel(); } else { StopLevel(); }
            if (Tabs.SelectedIndex == PhoneTab) { ShowPhoneInfo(); }
            if (Tabs.SelectedIndex == RecorderTab) { ShowRecorder(); }
        }

        // ---------- Torch ----------

        private async void TorchButton_Click(object sender, RoutedEventArgs e)
        {
            if (lamp != null)
            {
                TurnTorchOff();
                return;
            }

            TorchButton.IsEnabled = false;
            try
            {
                Lamp found = await Lamp.GetDefaultAsync();
                if (found == null)
                {
                    TorchStatus.Text = "This phone has no flash the app can use.";
                }
                else
                {
                    found.IsEnabled = true;
                    lamp = found;
                    // If the screen locked, the app would be suspended and the torch would go out.
                    keepScreenOn.RequestActive();
                    TorchStatus.Text = "Screen stays on while the torch is on.";
                }
            }
            catch (Exception ex)
            {
                TorchStatus.Text = "Couldn't turn on the flash: " + ex.Message;
            }

            TorchButton.IsEnabled = true;
            UpdateTorchButton();
        }

        private void TurnTorchOff()
        {
            if (lamp == null) { return; }

            Lamp old = lamp;
            lamp = null;
            try { old.IsEnabled = false; } catch (Exception) { /* the camera may have taken it */ }
            old.Dispose();
            keepScreenOn.RequestRelease();
            TorchStatus.Text = "Tap to turn the flash on.";
            UpdateTorchButton();
        }

        private void UpdateTorchButton()
        {
            TorchButton.IsChecked = lamp != null;
            TorchButton.Content = lamp != null ? "on" : "off";
        }

        // ---------- Spirit level ----------

        private void StartLevel()
        {
            if (levelRunning) { return; }
            if (accelerometer == null)
            {
                LevelText.Text = "No accelerometer found";
                return;
            }

            accelerometer.ReportInterval = Math.Max(accelerometer.MinimumReportInterval, 33);
            accelerometer.ReadingChanged += OnReading;
            levelRunning = true;
        }

        private void StopLevel()
        {
            if (!levelRunning) { return; }
            accelerometer.ReadingChanged -= OnReading;
            accelerometer.ReportInterval = 0; // back to the system default
            levelRunning = false;
        }

        private async void OnReading(Accelerometer sender, AccelerometerReadingChangedEventArgs args)
        {
            double x = args.Reading.AccelerationX;
            double y = args.Reading.AccelerationY;
            double z = args.Reading.AccelerationZ;

            // Sensor events arrive on a background thread; the UI can only be touched on its own.
            await Dispatcher.RunAsync(CoreDispatcherPriority.Normal, () => ShowTilt(x, y, z));
        }

        private void ShowTilt(double x, double y, double z)
        {
            double sideways = Math.Sqrt(x * x + y * y);
            double degrees = Math.Atan2(sideways, Math.Abs(z)) * 180.0 / Math.PI;

            // The bubble floats to the high side and hits the rim at 30 degrees.
            const double rim = 110.0;
            double distance = Math.Min(degrees / 30.0, 1.0) * rim;
            double scale = sideways > 0.0001 ? distance / sideways : 0.0;
            BubbleMove.X = -x * scale;
            BubbleMove.Y = y * scale;

            bool level = degrees < 1.0;
            Bubble.Fill = level ? levelBrush : tiltedBrush;
            LevelText.Text = level ? "level" : degrees.ToString("0.0") + "\u00B0";
        }

        // ---------- Phone info ----------

        private void Refresh_Click(object sender, RoutedEventArgs e)
        {
            ShowPhoneInfo();
        }

        private void ShowPhoneInfo()
        {
            InfoList.Children.Clear();

            AddInfo("Model", () =>
            {
                var device = new EasClientDeviceInformation();
                return device.SystemManufacturer + " " + device.SystemProductName;
            });
            AddInfo("Firmware", () => new EasClientDeviceInformation().SystemFirmwareVersion);
            AddInfo("Windows build", GetWindowsBuild);
            AddInfo("Battery", GetBattery);
            AddInfo("Memory this app can use", () => (MemoryManager.AppMemoryUsageLimit / 1048576) + " MB");
            AddInfo("Processor cores", () => Environment.ProcessorCount.ToString());
            AddInfo("Screen", () =>
            {
                DisplayInformation display = DisplayInformation.GetForCurrentView();
                return display.RawDpiX.ToString("0") + " dpi, " + (display.RawPixelsPerViewPixel * 100).ToString("0") + "% scale";
            });
        }

        private void AddInfo(string label, Func<string> read)
        {
            string value;
            try { value = read(); } catch (Exception) { value = "not available"; }
            if (string.IsNullOrWhiteSpace(value)) { value = "not available"; }

            InfoList.Children.Add(new TextBlock { Text = label, Opacity = 0.6 });
            InfoList.Children.Add(new TextBlock
            {
                Text = value,
                FontSize = 22,
                TextWrapping = TextWrapping.Wrap,
                Margin = new Thickness(0, 0, 0, 16)
            });
        }

        // ---------- System Event Recorder ----------

        private async void OnRecorderChanged()
        {
            await Dispatcher.RunAsync(CoreDispatcherPriority.Low, () =>
            {
                if (Tabs.SelectedIndex == RecorderTab) { ShowRecorder(); }
            });
        }

        private void ShowRecorder()
        {
            settingSwitch = true;
            RecorderSwitch.IsOn = EventRecorder.IsOn;
            settingSwitch = false;

            string recent = EventRecorder.ReadRecent(60);
            RecorderLog.Text = recent.Length > 0 ? recent : "Nothing recorded yet.";
        }

        private async void RecorderSwitch_Toggled(object sender, RoutedEventArgs e)
        {
            if (settingSwitch) { return; }

            RecorderSwitch.IsEnabled = false;
            try
            {
                if (RecorderSwitch.IsOn)
                {
                    bool background = await EventRecorder.StartAsync();
                    RecorderStatus.Text = background
                        ? "Recording, and it carries on when you close the app. Newest events are at the top."
                        : "Recording, but Windows is limiting it in the background. The log below says why.";
                }
                else
                {
                    EventRecorder.Stop();
                    RecorderStatus.Text = "Stopped. The log is still here until you clear it.";
                }
            }
            catch (Exception ex)
            {
                RecorderStatus.Text = "Something went wrong: " + ex.Message;
            }
            RecorderSwitch.IsEnabled = true;
            ShowRecorder();
        }

        private async void SaveLog_Click(object sender, RoutedEventArgs e)
        {
            try
            {
                var picker = new FileSavePicker
                {
                    SuggestedStartLocation = PickerLocationId.DocumentsLibrary,
                    SuggestedFileName = "System Event Recorder " + DateTime.Now.ToString("yyyy-MM-dd HHmm")
                };
                picker.FileTypeChoices.Add("Text file", new List<string> { ".txt" });
                StorageFile file = await picker.PickSaveFileAsync();
                if (file == null) { return; }
                await FileIO.WriteTextAsync(file, EventRecorder.ReadAll());
                RecorderStatus.Text = "Saved as " + file.Name;
            }
            catch (Exception ex)
            {
                RecorderStatus.Text = "Couldn't save the log: " + ex.Message;
            }
        }

        private async void ClearLog_Click(object sender, RoutedEventArgs e)
        {
            var ask = new ContentDialog
            {
                Title = "Clear the log?",
                Content = "This deletes everything recorded so far.",
                PrimaryButtonText = "clear",
                SecondaryButtonText = "keep"
            };
            if (await ask.ShowAsync() != ContentDialogResult.Primary) { return; }
            EventRecorder.Clear();
            ShowRecorder();
        }

        private static string GetWindowsBuild()
        {
            // The version comes back as one big number with four 16-bit parts packed inside.
            ulong v = ulong.Parse(AnalyticsInfo.VersionInfo.DeviceFamilyVersion);
            return ((v >> 48) & 0xFFFF) + "." + ((v >> 32) & 0xFFFF) + "." + ((v >> 16) & 0xFFFF) + "." + (v & 0xFFFF);
        }

        private static string GetBattery()
        {
            BatteryReport report = Battery.AggregateBattery.GetReport();
            int? left = report.RemainingCapacityInMilliwattHours;
            int? full = report.FullChargeCapacityInMilliwattHours;
            if (left == null || full == null || full.Value == 0) { return report.Status.ToString(); }
            return (100 * left.Value / full.Value) + "% (" + report.Status + ")";
        }
    }
}
