using System.Windows;
using System.Windows.Interop;
using Conduit.App.Services;
using Conduit.App.ViewModels;
using Conduit.Core.Logging;
using Conduit.Core.Models;
using Conduit.Core.Networking;
using Conduit.Core.Storage;
using MessageBox = System.Windows.MessageBox;

namespace Conduit.App;

public partial class MainWindow : Window
{
    private const int WM_CLIPBOARDUPDATE = 0x031D;

    private readonly ConduitNode _node;
    private readonly FeatureCoordinator _coordinator;
    private readonly ClipboardService _clipboard;
    private readonly NotificationService _notifications;
    private readonly MainViewModel _vm;

    public MainWindow(ConduitNode node, AppStore store, FeatureCoordinator coordinator,
        ClipboardService clipboard, NotificationService notifications)
    {
        _node = node;
        _coordinator = coordinator;
        _clipboard = clipboard;
        _notifications = notifications;

        InitializeComponent();
        _vm = new MainViewModel(node, coordinator, notifications);
        DataContext = _vm;
    }

    protected override void OnSourceInitialized(EventArgs e)
    {
        base.OnSourceInitialized(e);
        var hwnd = new WindowInteropHelper(this).Handle;
        HwndSource.FromHwnd(hwnd)?.AddHook(WndProc);
        NativeMethods.AddClipboardFormatListener(hwnd);

        // Dark title bar to match the app (Windows 10 2004+ / Windows 11).
        int useDark = 1;
        NativeMethods.DwmSetWindowAttribute(hwnd, 20, ref useDark, sizeof(int));
    }

    private IntPtr WndProc(IntPtr hwnd, int msg, IntPtr wParam, IntPtr lParam, ref bool handled)
    {
        if (msg == WM_CLIPBOARDUPDATE) _clipboard.OnClipboardChanged();
        return IntPtr.Zero;
    }

    protected override void OnClosing(System.ComponentModel.CancelEventArgs e)
    {
        // Minimize to tray instead of exiting.
        e.Cancel = true;
        Hide();
    }

    // ---- Target resolution ----------------------------------------------------

    private DeviceInfo? Find(string deviceId) =>
        _node.KnownDevices.FirstOrDefault(d => d.DeviceId == deviceId);

    /// <summary>
    /// The device the detail pane's actions apply to: the selected device (what the user is
    /// looking at), falling back to the first connected peer.
    /// </summary>
    private DeviceInfo? TargetDevice()
    {
        if (_vm.Selected is { } row && Find(row.DeviceId) is { } selected) return selected;

        var connected = _node.KnownDevices.FirstOrDefault(d => _node.IsConnected(d.DeviceId));
        if (connected is not null) return connected;

        _vm.ShowToast("Select a device first.");
        return null;
    }

    // ---- Pairing prompt -------------------------------------------------------

    private void OnAcceptPairing(object sender, RoutedEventArgs e) => RespondToPairing(sender, true);

    private void OnRejectPairing(object sender, RoutedEventArgs e) => RespondToPairing(sender, false);

    private void RespondToPairing(object sender, bool accepted)
    {
        if (sender is System.Windows.Controls.Button { CommandParameter: PairingRequestEventArgs prompt })
            _vm.RespondToPairing(prompt, accepted);
    }

    // ---- Flyout drawer --------------------------------------------------------

    private void OnToggleDrawer(object sender, RoutedEventArgs e) => _vm.DrawerOpen = !_vm.DrawerOpen;

    private void CancelTransfer_Click(object sender, RoutedEventArgs e)
    {
        if (sender is System.Windows.Controls.Button { Tag: string id }) _vm.CancelFileTransfer(id);
    }

    private void OnCloseDrawer(object sender, RoutedEventArgs e) => _vm.DrawerOpen = false;

    private void OnCloseDrawer(object sender, System.Windows.Input.MouseButtonEventArgs e) => _vm.DrawerOpen = false;

    /// <summary>Picking a device from the drawer closes it, revealing that device's detail.</summary>
    private void OnDeviceSelected(object sender, System.Windows.Controls.SelectionChangedEventArgs e)
    {
        if (_vm.Selected is not null) _vm.DrawerOpen = false;
    }

    // ---- Device row action (Pair or Connect) ----------------------------------

    private async void OnDeviceAction(object sender, RoutedEventArgs e)
    {
        if (sender is not FrameworkElement { DataContext: DeviceRow row }) return;
        if (Find(row.DeviceId) is not { } device) return;

        try
        {
            if (device.IsPaired)
            {
                await _node.ConnectAsync(device);
            }
            else
            {
                await _node.StartPairingAsync(device);
            }
        }
        catch (Exception ex)
        {
            ConduitLog.For("UI").Warning(ex, "Device action failed");
            MessageBox.Show($"Could not complete the action: {ex.Message}", "Conduit");
        }
    }

    private async void OnDisconnect(object sender, RoutedEventArgs e)
    {
        if (sender is not FrameworkElement { DataContext: DeviceRow row }) return;
        if (Find(row.DeviceId) is not { } device) return;
        await _node.DisconnectAsync(device.DeviceId);
    }

    /// <summary>Forget a paired device — drops the session, deletes the pairing, removes it from the list.</summary>
    private async void OnForget(object sender, RoutedEventArgs e)
    {
        if (sender is not FrameworkElement { DataContext: DeviceRow row }) return;
        var confirm = MessageBox.Show(
            $"Forget “{row.Name}”?\n\nThis removes the pairing. You'll need to pair again to reconnect.",
            "Forget device", MessageBoxButton.OKCancel, MessageBoxImage.Warning);
        if (confirm != MessageBoxResult.OK) return;
        await _node.ForgetAsync(row.DeviceId);
    }

    // ---- Dashboard actions ----------------------------------------------------

    private async void OnSendClipboard(object sender, RoutedEventArgs e)
    {
        if (TargetDevice() is not { } device) return;
        string text = System.Windows.Clipboard.ContainsText() ? System.Windows.Clipboard.GetText() : "";
        if (string.IsNullOrEmpty(text)) { _vm.ShowToast("Clipboard has no text to send."); return; }
        if (ReportSend(await _coordinator.SendClipboardAsync(device.DeviceId, text)))
            _vm.ShowToast($"📋  Clipboard sent to {device.Name}");
    }

    private async void OnSendFile(object sender, RoutedEventArgs e)
    {
        if (TargetDevice() is not { } device) return;
        var dlg = new Microsoft.Win32.OpenFileDialog { Title = "Send file to phone" };
        if (dlg.ShowDialog() == true)
        {
            await _coordinator.SendFileAsync(device.DeviceId, dlg.FileName);
            _vm.ShowToast($"Sending {System.IO.Path.GetFileName(dlg.FileName)} to {device.Name}…");
        }
    }

    private void OnSearchKeyDown(object sender, System.Windows.Input.KeyEventArgs e)
    {
        if (e.Key == System.Windows.Input.Key.Enter) OnSearchFiles(sender, e);
    }

    private void OnLinkKeyDown(object sender, System.Windows.Input.KeyEventArgs e)
    {
        if (e.Key == System.Windows.Input.Key.Enter) OnOpenLink(sender, e);
    }

    private async void OnOpenLink(object sender, RoutedEventArgs e)
    {
        if (TargetDevice() is not { } d) return;
        string url = LinkBox.Text?.Trim() ?? "";
        if (url.Length == 0) { _vm.ShowToast("Enter a link to open."); return; }
        if (!ReportSend(await _coordinator.SendOpenLinkAsync(d.DeviceId, url))) return;
        LinkBox.Clear();
        _vm.ShowToast($"🌐  Opening link on {d.Name}…");
    }

    private async void OnSearchFiles(object sender, RoutedEventArgs e)
    {
        if (TargetDevice() is not { } d) return;
        string query = SearchBox.Text?.Trim() ?? "";
        if (query.Length < 2)
        {
            _vm.ShowToast("Type at least 2 characters to search.");
            return;
        }
        var requestId = System.Guid.NewGuid().ToString("N");
        _vm.BeginSearch(requestId);
        if (!ReportSend(await _coordinator.SendFileSearchAsync(d.DeviceId, query, requestId)) &&
            _vm.ActiveSearchId == requestId) _vm.ClearSearch();
    }

    private async void OnClearSearch(object sender, RoutedEventArgs e)
    {
        var requestId = _vm.ActiveSearchId;
        SearchBox.Clear();
        _vm.ClearSearch();
        // Tell the phone to abort the walk it's still running for this search.
        if (requestId is not null && TargetDevice() is { } d)
            ReportSend(await _coordinator.SendFileSearchCancelAsync(d.DeviceId, requestId));
    }

    private async void OnDownloadResult(object sender, RoutedEventArgs e)
    {
        if (sender is not FrameworkElement { DataContext: SearchResultRow row }) return;
        if (TargetDevice() is not { } d) return;
        ReportSend(await _coordinator.SendFileRequestAsync(d.DeviceId, row.Id));
    }

    private async void OnBrowseFiles(object sender, RoutedEventArgs e)
    {
        if (TargetDevice() is not { } d) return;
        var requestId = _vm.StartBrowse();
        ReportSend(await _coordinator.SendDirListAsync(d.DeviceId, requestId, "")); // empty token = list the roots
    }

    // Open a folder or download a file, depending on the entry the user tapped.
    private async void OnBrowseEntry(object sender, RoutedEventArgs e)
    {
        if (sender is not FrameworkElement { DataContext: BrowseRow row }) return;
        if (TargetDevice() is not { } d) return;
        if (row.IsDir)
        {
            var requestId = _vm.Navigate();
            ReportSend(await _coordinator.SendDirListAsync(d.DeviceId, requestId, row.Token));
        }
        else
        {
            ReportSend(await _coordinator.SendFileRequestAsync(d.DeviceId, row.Token));
        }
    }

    private async void OnBrowseUp(object sender, RoutedEventArgs e)
    {
        if (TargetDevice() is not { } d) return;
        if (_vm.BrowseParent is not { } parent) return;
        var requestId = _vm.Navigate();
        ReportSend(await _coordinator.SendDirListAsync(d.DeviceId, requestId, parent));
    }

    private void OnCloseBrowse(object sender, RoutedEventArgs e) => _vm.CloseBrowse();

    private async void OnLockPhone(object sender, RoutedEventArgs e)
    {
        if (TargetDevice() is not { } d) return;
        if (ReportSend(await _coordinator.SendRemoteCommandAsync(d.DeviceId, "lock")))
            _vm.ShowToast($"🔒  Locking {d.Name}…");
    }

    private bool _ringing;
    private async void OnRingPhone(object sender, RoutedEventArgs e)
    {
        if (TargetDevice() is not { } d) return;
        if (_ringing)
        {
            if (!ReportSend(await _coordinator.SendRemoteCommandAsync(d.DeviceId, "ring-stop"))) return;
            _ringing = false;
            RingLabel.Text = "Ring phone";
            _vm.ShowToast($"Sent stop-ring command to {d.Name}");
        }
        else
        {
            if (!ReportSend(await _coordinator.SendRemoteCommandAsync(d.DeviceId, "ring"))) return;
            _ringing = true;
            RingLabel.Text = "Stop ringing";
            _vm.ShowToast($"Ringing {d.Name}…");
        }
    }

    private async void OnMediaPrev(object sender, RoutedEventArgs e)
    {
        if (TargetDevice() is { } d) ReportSend(await _coordinator.SendMediaCommandAsync(d.DeviceId, "prev"));
    }

    private async void OnMediaPlayPause(object sender, RoutedEventArgs e)
    {
        if (TargetDevice() is { } d) ReportSend(await _coordinator.SendMediaCommandAsync(d.DeviceId, "pause"));
    }

    private async void OnMediaNext(object sender, RoutedEventArgs e)
    {
        if (TargetDevice() is { } d) ReportSend(await _coordinator.SendMediaCommandAsync(d.DeviceId, "next"));
    }

    private bool ReportSend(bool transmitted)
    {
        if (!transmitted) _vm.ShowToast("Couldn't send to the device.");
        return transmitted;
    }

    // Which phone camera is currently feeding the webcam: "front" (selfie) or "back".
    private string _webcamFacing = "front";

    private async void OnToggleWebcam(object sender, RoutedEventArgs e)
    {
        if (TargetDevice() is not { } d) return;
        var webcam = App.Instance.Webcam;

        if (!webcam.IsRunning)
        {
            if (_coordinator.CreateVideoRequest(d.DeviceId, VideoKind.Webcam) is not { } request) return;
            // Starts (and, first time, installs+registers) the virtual camera — may prompt for UAC.
            if (!webcam.Start(request))
            {
                MessageBox.Show(
                    "Couldn't start the virtual camera. The one-time setup needs administrator approval.",
                    "Conduit");
                return;
            }
            webcam.Stopped -= OnWebcamStopped;
            webcam.Stopped += OnWebcamStopped;
            _webcamFacing = "front"; // the phone opens the front camera by default
            WebcamLabel.Text = "Stop webcam";
            UpdateSwitchCameraButton(running: true);
            if (!await _coordinator.SendWebcamStartAsync(request, _webcamFacing) &&
                ReferenceEquals(webcam.Request, request)) webcam.Stop();
        }
        else
        {
            webcam.Stop();
        }
    }

    private async void OnSwitchCamera(object sender, RoutedEventArgs e)
    {
        if (App.Instance.Webcam.Request is not { } request) return;

        _webcamFacing = _webcamFacing == "front" ? "back" : "front";
        await _coordinator.SendWebcamSwitchAsync(request, _webcamFacing);
        UpdateSwitchCameraButton(running: ReferenceEquals(App.Instance.Webcam.Request, request));
    }

    private void OnWebcamStopped(VideoRequest request)
    {
        WebcamLabel.Text = "Use phone as webcam";
        UpdateSwitchCameraButton(running: false);
        _ = _coordinator.SendWebcamStopAsync(request);
    }

    // Shows the switch button only while streaming, and labels it with the camera it will switch *to*.
    private void UpdateSwitchCameraButton(bool running)
    {
        SwitchCameraButton.Visibility = running ? Visibility.Visible : Visibility.Collapsed;
        SwitchCameraButton.IsEnabled = running;
        SwitchCameraLabel.Text = _webcamFacing == "front"
            ? "Switch to back camera"
            : "Switch to front camera";
    }

    private async void OnToggleScreen(object sender, RoutedEventArgs e)
    {
        if (TargetDevice() is not { } d) return;
        var screen = App.Instance.ScreenMirror;

        if (!screen.IsRunning)
        {
            if (_coordinator.CreateVideoRequest(d.DeviceId, VideoKind.Screen) is not { } request) return;
            // Opens the (initially "waiting") window and starts the decoder + receiver.
            if (!screen.Start(request))
            {
                MessageBox.Show("Couldn't start the screen mirror decoder.", "Conduit");
                return;
            }
            // Reset the button when the user closes the mirror window.
            screen.Closed -= OnScreenClosed;
            screen.Closed += OnScreenClosed;
            ScreenLabel.Text = "Stop mirroring";
            if (!await _coordinator.SendScreenStartAsync(request) &&
                ReferenceEquals(screen.Request, request)) screen.Stop();
        }
        else
        {
            screen.Stop();
        }
    }

    // Clears the PC's mirrored-notification list only — the phone's notifications are untouched.
    private void OnClearNotifications(object sender, RoutedEventArgs e) => _notifications.Clear();

    // Removes a single mirrored notification from the PC list only.
    private void OnDismissNotification(object sender, RoutedEventArgs e)
    {
        if ((sender as FrameworkElement)?.DataContext is MirroredNotification n)
            _notifications.Remove(n.Key);
    }

    private void OnScreenClosed(VideoRequest request)
    {
        // The user closed the mirror window — tell the phone to stop and reset the button.
        Dispatcher.Invoke(() =>
        {
            ScreenLabel.Text = "Mirror phone screen";
            _ = _coordinator.SendScreenStopAsync(request);
        });
    }
}

internal static class NativeMethods
{
    [System.Runtime.InteropServices.DllImport("user32.dll", SetLastError = true)]
    public static extern bool AddClipboardFormatListener(IntPtr hwnd);

    [System.Runtime.InteropServices.DllImport("dwmapi.dll")]
    public static extern int DwmSetWindowAttribute(IntPtr hwnd, int attr, ref int value, int size);
}
