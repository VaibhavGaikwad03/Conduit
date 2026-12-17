using System.Runtime.InteropServices;
using Conduit.Core.Logging;
using Conduit.Core.Networking;
using Serilog;

namespace Conduit.App.Services;

/// <summary>
/// Drives the "mirror phone screen" feature on the Windows side: opens a window, brings up the
/// native H.264 decoder, receives the phone's screen stream, and blits each decoded BGRA frame
/// into the window. The mirror image resizes itself to the phone's actual resolution.
/// </summary>
public sealed class ScreenMirrorService : IDisposable
{
    private readonly ILogger _log = ConduitLog.For("Screen");
    private readonly object _gate = new();

    private VideoStreamReceiver? _receiver;
    private ScreenMirrorWindow? _window;
    // Held in a field so the GC can't collect the thunk while native code holds the pointer.
    private ConduitScreenNative.ScreenFrameCallback? _callback;
    private byte[] _frameBuf = [];
    private int _renderPending;

    public bool IsRunning { get; private set; }

    /// <summary>Raised when the user closes the mirror window, so the caller can tell the phone to stop.</summary>
    public event Action<VideoRequest>? Closed;
    public VideoRequest? Request { get; private set; }

    /// <summary>Opens the window and starts decoding/receiving for the requesting session.</summary>
    public bool Start(VideoRequest request)
    {
        lock (_gate)
        {
            if (IsRunning) return true;
            var deviceId = request.Session.DeviceId;

            _callback = OnDecodedFrame;
            int hr = ConduitScreenNative.ConduitScreenFeedStart(_callback);
            if (hr < 0)
            {
                _log.Error("ConduitScreenFeedStart failed: 0x{Hr:X8}", hr);
                _callback = null;
                return false;
            }

            var receiver = new VideoStreamReceiver(request, OnEncodedFrame, VideoStreamReceiver.ScreenPort);
            receiver.Ended += () => System.Windows.Application.Current.Dispatcher.BeginInvoke(() =>
            {
                if (ReferenceEquals(_receiver, receiver)) Stop();
            });
            if (!receiver.Start())
            {
                ConduitScreenNative.ConduitScreenFeedStop();
                _callback = null;
                return false;
            }
            _window = new ScreenMirrorWindow();
            _window.Closed += (_, _) => StopInternal(fromUi: true);
            // Forward the window's input to the phone.
            _window.Tapped += (x, y) => _ = App.Instance.Coordinator.SendInputTapAsync(deviceId, x, y);
            _window.Swiped += (x1, y1, x2, y2, ms) => _ = App.Instance.Coordinator.SendInputSwipeAsync(deviceId, x1, y1, x2, y2, ms);
            _window.KeyPressed += k => _ = App.Instance.Coordinator.SendInputKeyAsync(deviceId, k);
            _window.TextTyped += t => _ = App.Instance.Coordinator.SendInputTextAsync(deviceId, t);
            _window.Show();

            _receiver = receiver;
            Request = request;

            IsRunning = true;
            _log.Information("Screen mirror started");
            return true;
        }
    }

    private void OnEncodedFrame(byte[] h264, int length) =>
        ConduitScreenNative.ConduitScreenFeedFrame(h264, length, 0);

    // Called by native code on the receive thread once per decoded frame.
    private void OnDecodedFrame(IntPtr bgra, int width, int height, int stride)
    {
        var win = _window;
        if (win is null || !IsRunning || Interlocked.Exchange(ref _renderPending, 1) != 0) return;

        int size = stride * height;
        if (_frameBuf.Length != size) _frameBuf = new byte[size];
        Marshal.Copy(bgra, _frameBuf, 0, size);
        var buf = _frameBuf;
        // Keep at most one UI update pending so decoder shutdown never waits on the UI thread.
        _ = win.Dispatcher.InvokeAsync(() =>
        {
            try
            {
                if (ReferenceEquals(win, _window) && Request?.Session.Closed.IsCancellationRequested == false)
                    win.UpdateFrame(buf, width, height, stride);
            }
            finally { Volatile.Write(ref _renderPending, 0); }
        });
    }

    public void Stop() => StopInternal(fromUi: false);

    private void StopInternal(bool fromUi)
    {
        ScreenMirrorWindow? toClose = null;
        VideoRequest? ended;
        lock (_gate)
        {
            if (!IsRunning) return;
            IsRunning = false;

            _receiver?.Stop();
            _receiver = null;
            ConduitScreenNative.ConduitScreenFeedStop();
            _callback = null;
            _frameBuf = [];
            ended = Request;
            Request = null;

            toClose = fromUi ? null : _window; // if the user closed it, it's already closing
            _window = null;
            _log.Information("Screen mirror stopped");
        }

        toClose?.Dispatcher.Invoke(() => toClose.Close());
        if (ended is not null) Closed?.Invoke(ended);
    }

    public void Dispose() => Stop();
}
