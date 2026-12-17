using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;
using Conduit.Core.Logging;
using Conduit.Core.Networking;

namespace Conduit.App.Services;

public sealed class VideoStreamReceiver(VideoRequest request, Action<byte[], int> onFrame, int port)
{
    public const int Port = 5463;
    public const int ScreenPort = 5464;

    private readonly TcpListener _listener = new(IPAddress.Any, port);
    private readonly CancellationTokenSource _stopping = new();
    private readonly object _decode = new();
    public event Action? Ended;

    public bool Start()
    {
        try { _listener.Start(); }
        catch (SocketException ex)
        {
            ConduitLog.For("Video").Warning(ex, "Could not open video listener on port {Port}", port);
            return false;
        }
        _ = Task.Run(ReceiveAsync);
        return true;
    }

    private async Task ReceiveAsync()
    {
        try
        {
            using var video = await VideoTransport.AcceptAsync(_listener, request, _stopping.Token);
            _listener.Stop();
            await video.ReadFramesAsync((buffer, length) =>
            {
                lock (_decode)
                {
                    if (!_stopping.IsCancellationRequested && !request.Session.Closed.IsCancellationRequested)
                        onFrame(buffer, length);
                }
            }, _stopping.Token);
        }
        catch (Exception ex) when (ex is IOException or InvalidDataException or SocketException
            or CryptographicException or OperationCanceledException)
        {
            if (!_stopping.IsCancellationRequested)
                ConduitLog.For("Video").Information("Video {Kind} ended ({Reason})", request.Kind, ex.GetType().Name);
        }
        catch (InvalidOperationException) when (_stopping.IsCancellationRequested) { }
        finally
        {
            _listener.Stop();
            if (!_stopping.IsCancellationRequested) Ended?.Invoke();
        }
    }

    public void Stop()
    {
        // Cancellation interrupts reads. Wait for an in-flight native decoder call before teardown.
        _stopping.Cancel();
        _listener.Stop();
        lock (_decode) { }
    }
}
