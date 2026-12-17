using System.IO;
using System.Runtime.InteropServices;
using Conduit.Core.Logging;
using Conduit.Core.Networking;
using Conduit.Core.Protocol;

namespace Conduit.App.Services;

/// <summary>Sends native H.264 from the primary display to the requesting phone.</summary>
public sealed class DesktopShareService : IDisposable
{
    public const int DefaultPort = 5466;
    private readonly Serilog.ILogger _log = ConduitLog.For("Desktop");
    private readonly object _gate = new();
    private VideoRequest? _request;
    private CancellationTokenSource? _stop;

    public void Start(string host, int port, VideoRequest request)
    {
        lock (_gate)
        {
            if (_request is not null) return;
            _request = request;
            var stop = CancellationTokenSource.CreateLinkedTokenSource(request.Session.Closed);
            _stop = stop;
            // Encoder startup can wait on the GPU. Keep the control packet pump free to
            // process disconnect and unpair while the video worker opens or stops capture.
            _ = Task.Run(() => ShareAsync(host, port, request, stop));
        }
    }

    private async Task ShareAsync(string host, int port, VideoRequest request, CancellationTokenSource stop)
    {
        try
        {
            using var stream = await VideoTransport.ConnectAsync(host, port, request, stop.Token).ConfigureAwait(false);
            using var closed = stop.Token.Register(stream.CloseSocket);
            byte[] frame = [];
            ConduitDesktopNative.DesktopFrameCallback callback = (data, length) =>
            {
                if (stop.IsCancellationRequested) return;
                try
                {
                    if (length is <= 0 or > VideoTransport.MaxFrameSize)
                        throw new InvalidDataException("Invalid desktop frame length");
                    if (frame.Length < length) frame = new byte[length];
                    Marshal.Copy(data, frame, 0, length);
                    stream.WriteFrame(frame, length);
                }
                catch (Exception ex)
                {
                    _log.Debug("Desktop video ended ({Reason})", ex.GetType().Name);
                    _ = stop.CancelAsync();
                }
            };

            stop.Token.ThrowIfCancellationRequested();
            int hr = ConduitDesktopNative.ConduitDesktopStart(callback);
            if (hr < 0)
            {
                _log.Error("ConduitDesktopStart failed: 0x{Hr:X8}", hr);
                return;
            }
            try { await Task.Delay(Timeout.InfiniteTimeSpan, stop.Token).ConfigureAwait(false); }
            finally
            {
                stream.CloseSocket();
                // The native stop joins the capture thread. It must run off that thread.
                ConduitDesktopNative.ConduitDesktopStop();
                GC.KeepAlive(callback);
            }
        }
        catch (OperationCanceledException) when (stop.IsCancellationRequested) { }
        catch (Exception ex) { _log.Warning("Could not share desktop video ({Reason})", ex.GetType().Name); }
        finally
        {
            lock (_gate)
            {
                _request = null;
                _stop = null;
            }
            stop.Dispose();
        }
    }

    public void Stop(VideoSession? session, Packet packet)
    {
        lock (_gate)
        {
            if (_request?.Matches(session, packet) == true) _stop?.Cancel();
        }
    }

    public void Dispose()
    {
        lock (_gate) _stop?.Cancel();
    }
}
