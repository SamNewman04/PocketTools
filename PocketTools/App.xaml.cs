using Windows.ApplicationModel.Activation;
using Windows.ApplicationModel.Background;
using Windows.UI.Xaml;
using Windows.UI.Xaml.Controls;

namespace PocketTools
{
    sealed partial class App : Application
    {
        public App()
        {
            this.InitializeComponent();
            this.Suspending += (s, e) => EventRecorder.Note("APP", "Pocket Tools left the screen");
            this.Resuming += (s, e) => EventRecorder.AppShown("Pocket Tools back on screen");
            this.UnhandledException += (s, e) => EventRecorder.Note("CRASH", "Pocket Tools: " + e.Message);
        }

        protected override void OnLaunched(LaunchActivatedEventArgs e)
        {
            Frame rootFrame = Window.Current.Content as Frame;
            if (rootFrame == null)
            {
                rootFrame = new Frame();
                Window.Current.Content = rootFrame;
            }

            if (rootFrame.Content == null)
            {
                rootFrame.Navigate(typeof(MainPage));
            }

            Window.Current.Activate();
            EventRecorder.AppShown("Pocket Tools opened");
        }

        // Windows calls this to run the recorder while the app is closed.
        protected override async void OnBackgroundActivated(BackgroundActivatedEventArgs args)
        {
            base.OnBackgroundActivated(args);
            BackgroundTaskDeferral deferral = args.TaskInstance.GetDeferral();
            try { await EventRecorder.HandleBackgroundAsync(args.TaskInstance.Task.Name); }
            finally { deferral.Complete(); }
        }
    }
}
