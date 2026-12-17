using System.IO;
using System.Runtime.CompilerServices;
using System.Security.Cryptography;
using System.Text.Json.Nodes;
using Conduit.Core.Logging;
using Conduit.Core.Models;
using Conduit.Core.Networking;
using Conduit.Core.Protocol;

namespace Conduit.App.Services;

public sealed record TransferProgress(string Id, string Name, bool IsSending, long Transferred, long Total,
    TransferState State, string? Reason = null)
{
    public bool Done => State == TransferState.Completed;
    public bool Failed => State == TransferState.Failed;
    public bool Finished => State is TransferState.Completed or TransferState.Failed or TransferState.Cancelled;
    public int Percent => Total > 0 ? (int)Math.Clamp(Transferred * 100 / Total, 0, 100) : Done ? 100 : 0;
}

public sealed class FileTransferService
{
    private readonly Serilog.ILogger _log = ConduitLog.For("FileTransfer");
    private readonly ConduitNode _node;
    private readonly string _folder;
    private readonly FileTransferLimits _limits;
    private readonly FileStreamService _stream;
    private readonly SemaphoreSlim _sendAttempts;
    private readonly object _gate = new();
    private readonly Dictionary<(PeerConnection, string, bool), Transfer> _active = [];
    private readonly ConditionalWeakTable<PeerConnection, HashSet<string>> _seen = new();
    private long _reserved;
    private bool _stopped;

    public event EventHandler<TransferProgress>? Progress;
    public event EventHandler<string>? FileReceived;

    public FileTransferService(ConduitNode node, string folder, FileTransferLimits? limits = null)
        : this(node, folder, limits, ConduitPorts.FileStream)
    {
    }

    internal FileTransferService(ConduitNode node, string folder, FileTransferLimits? limits, int streamPort)
    {
        _node = node;
        _folder = Path.GetFullPath(folder);
        _limits = limits ?? new();
        _limits.Validate();
        _sendAttempts = new SemaphoreSlim(_limits.Concurrent);
        Directory.CreateDirectory(_folder);
        _stream = new FileStreamService(node, this, streamPort);
    }

    public void Start() => _stream.Start();

    public void Stop()
    {
        Transfer[] active;
        lock (_gate) { _stopped = true; active = [.. _active.Values]; }
        _stream.Stop();
        foreach (var transfer in active) End(transfer, TransferState.Cancelled, "Service stopped");
    }

    internal sealed class Transfer(PeerConnection session, string id, string name, long size, bool sending, bool raw)
    {
        internal readonly object Gate = new();
        internal readonly string UiId = Guid.NewGuid().ToString("N");
        internal readonly PeerConnection Session = session;
        internal readonly string Id = id;
        internal readonly string Name = name;
        internal readonly long Size = size;
        internal readonly bool Sending = sending;
        internal readonly bool Raw = raw;
        internal readonly CancellationTokenSource Deadline = CancellationTokenSource.CreateLinkedTokenSource(session.Closed);
        internal readonly TaskCompletionSource<bool> Accepted = new(TaskCreationOptions.RunContinuationsAsynchronously);
        internal readonly TaskCompletionSource<bool> Result = new(TaskCreationOptions.RunContinuationsAsynchronously);
        internal readonly FileIntegrity Integrity = new(size);
        internal CancellationToken Token;
        internal CancellationTokenRegistration Expiration;
        internal TransferState State = TransferState.Offered;
        internal bool Terminal => State is TransferState.Completed or TransferState.Failed or TransferState.Cancelled;
        internal bool Pending;
        internal bool Worker = sending;
        internal bool Released;
        internal bool Announced;
        internal int Block;
        internal int LastPercent = -1;
        internal long Received;
        internal byte[]? Grant;
        internal byte[]? Digest;
        internal FileStream? Output;
        internal string? Part;
    }

    public Task SendFileAsync(string deviceId, string path) =>
        SendFileAsync(_node.AuthenticatedSessionFor(deviceId), path);

    internal Task SendFileAsync(PeerConnection? session, string path)
    {
        if (_sendAttempts.Wait(0)) return Task.Run(() => SendFileCoreAsync(session, path));
        Report(new TransferProgress(Guid.NewGuid().ToString("N"), Path.GetFileName(path), true, 0, 0,
            TransferState.Failed, "Transfer capacity reached"));
        return Task.CompletedTask;
    }

    private async Task SendFileCoreAsync(PeerConnection? session, string path)
    {
        Transfer? transfer = null;
        string name = "File";
        try
        {
            name = Path.GetFileName(path);
            if (session?.IsAuthenticated != true) throw new IOException("Peer is disconnected");
            if (!session.SupportsVerifiedFiles) throw new IOException("Update the peer to enable verified file transfers");
            if (!FileTransferPolicy.SafeName(name)) throw new IOException("Unsafe filename");
            // Reserve capacity before opening the file, including when invoked by remote file requests.
            var size = new FileInfo(path).Length;
            if (size > _limits.FileBytes) throw new IOException("File exceeds the size limit");
            var raw = size >= FileTransferPolicy.StreamThreshold;
            if (raw && session.RemoteAddress is null) throw new IOException("Peer address unavailable");
            transfer = Reserve(session, Guid.NewGuid().ToString("N"), name, size, true, raw);
            using var source = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read,
                1, FileOptions.Asynchronous | FileOptions.SequentialScan);
            if (source.Length != size) throw new IOException("Source size changed");
            var t = transfer;
            Task sendOffer;
            lock (t.Gate)
            {
                CheckLive(t);
                t.Announced = true;
                sendOffer = t.Session.SendAuthenticatedAsync(Message(PacketType.FileOffer, t.Id, b =>
                {
                    b["name"] = t.Name;
                    b["size"] = t.Size;
                    b["stream"] = t.Raw;
                }), t.Token);
            }
            await sendOffer;
            await t.Accepted.Task.WaitAsync(t.Token);
            lock (t.Gate)
            {
                CheckLive(t);
                Transition(t, TransferState.Transferring);
            }

            if (t.Raw) await _stream.SendAsync(t, source);
            else await SendChunksAsync(t, source);
            await t.Result.Task.WaitAsync(t.Token);
        }
        catch (Exception ex)
        {
            if (transfer is { } t)
            {
                if (End(t, TransferState.Failed, Failure(t, ex)) && t.Announced)
                    Notify(t.Session, CancelMessage(t, failed: true));
            }
            else Report(new TransferProgress(Guid.NewGuid().ToString("N"), name, true, 0, 0,
                TransferState.Failed, ex is IOException ? ex.Message : "Could not open file"));
        }
        finally
        {
            if (transfer is not null) FinishWorker(transfer);
            _sendAttempts.Release();
        }
    }

    private async Task SendChunksAsync(Transfer t, FileStream source)
    {
        var buffer = new byte[t.Block];
        while (t.Integrity.Bytes < t.Size)
        {
            int count = (int)Math.Min(buffer.Length, t.Size - t.Integrity.Bytes);
            await source.ReadExactlyAsync(buffer.AsMemory(0, count), t.Token);
            var sequence = RecordSent(t, buffer.AsSpan(0, count));
            await t.Session.SendAuthenticatedAsync(Message(PacketType.FileChunk, t.Id, b =>
            {
                b["seq"] = sequence;
                b["dataB64"] = Convert.ToBase64String(buffer, 0, count);
            }), t.Token);
        }
        if (await source.ReadAsync(buffer.AsMemory(0, 1), t.Token) != 0)
            throw new InvalidDataException("Source size changed");
        var digest = MarkSent(t);
        await t.Session.SendAuthenticatedAsync(Message(PacketType.FileComplete, t.Id, b =>
        {
            b["size"] = t.Size;
            b["chunks"] = t.Integrity.Sequence;
            b["sha256"] = Hex(digest);
        }), t.Token);
    }

    internal long RecordSent(Transfer t, ReadOnlySpan<byte> data)
    {
        lock (t.Gate)
        {
            CheckLive(t);
            long seq = t.Integrity.Sequence;
            t.Integrity.Add(seq, data);
            UpdateProgress(t);
            return seq;
        }
    }

    internal byte[] MarkSent(Transfer t)
    {
        lock (t.Gate)
        {
            CheckLive(t);
            t.Digest = t.Integrity.Finish(t.Size);
            Transition(t, TransferState.Verifying);
            return t.Digest;
        }
    }

    internal void HandlePacket(Packet packet, PeerConnection session)
    {
        if (!session.IsAuthenticated || !session.SupportsVerifiedFiles) return;
        string? id = FileTransferPolicy.Text(packet, "transferId");
        if (!FileTransferPolicy.IsHex(id, 32)) return;
        if (packet.Type == PacketType.FileOffer)
        {
            ReceiveOffer(packet, session, id!);
            return;
        }

        bool sending;
        switch (packet.Type)
        {
            case PacketType.FileAccept:
            case PacketType.FileResult:
                sending = true;
                break;
            case PacketType.FileCancel:
                if (FileTransferPolicy.Flag(packet, "sending") is not bool remoteSending) return;
                sending = !remoteSending;
                break;
            default:
                sending = false;
                break;
        }

        var t = Find(session, id!, sending);
        if (t is null) return;
        try
        {
            lock (t.Gate)
            {
                if (t.Terminal) return;
                CheckLive(t);
                switch (packet.Type)
                {
                    case PacketType.FileAccept:
                    {
                        var grant = FileTransferPolicy.Text(packet, "grant");
                        var limit = FileTransferPolicy.Number(packet, "blockBytes");
                        if (t.State != TransferState.Offered || !FileTransferPolicy.IsHex(grant, 64) ||
                            limit < 1024 || limit > (t.Raw ? FileTransferLimits.MaxBlock : FileTransferLimits.MaxChunk))
                            throw new InvalidDataException("Invalid transfer acceptance");
                        t.Grant = Convert.FromHexString(grant!);
                        t.Block = (int)Math.Min(limit, t.Raw ? _limits.BlockBytes : _limits.ChunkBytes);
                        Transition(t, TransferState.Accepted);
                        t.Accepted.TrySetResult(true);
                        break;
                    }
                    case PacketType.FileResult:
                        if (FileTransferPolicy.Flag(packet, "ok") == false)
                            End(t, TransferState.Failed, PeerFailure(FileTransferPolicy.Text(packet, "reason")));
                        else if (FileTransferPolicy.Flag(packet, "ok") == true && t.State == TransferState.Verifying &&
                            FileTransferPolicy.Number(packet, "size") == t.Size &&
                            FileTransferPolicy.Text(packet, "sha256") == Hex(t.Digest!))
                            End(t, TransferState.Completed);
                        else
                            throw new InvalidDataException("Invalid receiver acknowledgement");
                        break;
                    case PacketType.FileCancel:
                        if (FileTransferPolicy.Flag(packet, "failed") is bool failed)
                            End(t, failed ? TransferState.Failed : TransferState.Cancelled,
                                failed ? "Peer could not complete the transfer" : "Cancelled by peer");
                        break;
                    case PacketType.FileChunk:
                        if (t.Raw) throw new InvalidDataException("Unexpected control-channel chunk");
                        ReceiveBytes(t, FileTransferPolicy.Number(packet, "seq"),
                            FileTransferPolicy.DecodeChunk(FileTransferPolicy.Text(packet, "dataB64"), t.Block));
                        break;
                    case PacketType.FileComplete:
                        var digest = FileTransferPolicy.Text(packet, "sha256");
                        if (t.Raw || !FileTransferPolicy.IsHex(digest, 64))
                            throw new InvalidDataException("Invalid file checksum");
                        QueueVerification(t, FileTransferPolicy.Number(packet, "size"),
                            Convert.FromHexString(digest!), FileTransferPolicy.Number(packet, "chunks"));
                        break;
                }
            }
        }
        catch (Exception ex) { FailTransfer(t, ex); }
    }

    private void ReceiveOffer(Packet packet, PeerConnection session, string id)
    {
        lock (_gate)
        {
            var seen = _seen.GetOrCreateValue(session);
            if (seen.Contains(id)) return;
            if (seen.Count == _limits.OffersPerSession)
            {
                Notify(session, ResultMessage(id, false, "offer-limit"));
                return;
            }
            seen.Add(id);
        }

        Transfer? t = null;
        string reason = "invalid-offer";
        try
        {
            var name = FileTransferPolicy.Text(packet, "name");
            var size = FileTransferPolicy.Number(packet, "size");
            if (!FileTransferPolicy.SafeName(name) || size < 0 || size > _limits.FileBytes ||
                FileTransferPolicy.Flag(packet, "stream") is not bool raw ||
                (!raw && size >= FileTransferPolicy.StreamThreshold)) throw new InvalidDataException("Invalid file offer");
            reason = "stream-unavailable";
            if (raw && !_stream.Listening) throw new IOException("File listener unavailable");
            reason = "busy";
            t = Reserve(session, id, name!, size, false, raw);
            lock (t.Gate)
            {
                CheckLive(t);
                reason = "storage";
                t.Part = Path.Combine(_folder, $".conduit-{Guid.NewGuid():N}.part");
                t.Output = new FileStream(t.Part, FileMode.CreateNew, FileAccess.Write, FileShare.None, 64 * 1024);
                t.Grant = RandomNumberGenerator.GetBytes(32);
                t.Block = raw ? _limits.BlockBytes : _limits.ChunkBytes;
                Transition(t, TransferState.Accepted);
                _ = SendAcceptanceAsync(t);
            }
        }
        catch (Exception ex)
        {
            if (ErrorCode(ex) == "disk-space") reason = "disk-space";
            if (t is null || End(t, TransferState.Failed, PeerFailure(reason)))
                Notify(session, ResultMessage(id, false, reason));
        }
    }

    private async Task SendAcceptanceAsync(Transfer t)
    {
        try
        {
            await t.Session.SendAuthenticatedAsync(Message(PacketType.FileAccept, t.Id, b =>
            {
                b["grant"] = Hex(t.Grant!);
                b["blockBytes"] = t.Block;
            }), t.Token);
        }
        catch (Exception ex) { FailTransfer(t, ex); }
    }

    private Transfer Reserve(PeerConnection session, string id, string name, long size, bool sending, bool raw)
    {
        Transfer t;
        lock (_gate)
        {
            if (_stopped || !session.IsAuthenticated) throw new IOException("Peer is disconnected");
            if (_active.Count >= _limits.Concurrent ||
                (long)(_active.Count + 1) * _limits.BufferCost > _limits.BufferBytes ||
                (!sending && _active.Values.Count(t => t.Pending) >= _limits.PendingOffers))
                throw new IOException("Transfer capacity reached");
            if (!sending)
            {
                long available = FileTransferPolicy.AvailableSpace(_folder);
                if (!FileTransferPolicy.HasSpace(available, _reserved, size, _limits.FreeSpaceReserve))
                    throw new IOException("Not enough free disk space", unchecked((int)0x80070070));
            }
            t = new Transfer(session, id, name, size, sending, raw);
            t.Token = t.Deadline.Token;
            t.Pending = !sending;
            _active.Add((session, id, sending), t);
            if (!sending) _reserved += size;
        }
        lock (t.Gate)
        {
            if (t.Terminal) return t;
            // Register after ownership is visible. The callback never blocks the session close.
            t.Expiration = t.Token.Register(() => _ = Task.Run(() =>
            {
                if (End(t, TransferState.Failed, t.Session.Closed.IsCancellationRequested ?
                    "Connection ended" : "Transfer timed out"))
                {
                    if (t.Sending && t.Announced) Notify(t.Session, CancelMessage(t, true));
                    if (!t.Sending) Notify(t.Session, ResultMessage(t.Id, false, "timeout"));
                }
            }));
            t.Deadline.CancelAfter(_limits.Timeout);
            Report(new TransferProgress(t.UiId, t.Name, sending, 0, size, TransferState.Offered));
            return t;
        }
    }

    internal Transfer? Find(PeerConnection session, string id, bool sending)
    {
        lock (_gate) return _active.GetValueOrDefault((session, id, sending));
    }

    internal byte[]? StreamGrant(Transfer t)
    {
        lock (t.Gate) return t.Raw && t.State == TransferState.Accepted && !t.Token.IsCancellationRequested ?
            t.Grant : null;
    }

    internal bool ClaimStream(Transfer t)
    {
        lock (t.Gate)
        {
            if (!t.Raw || t.State != TransferState.Accepted || !t.Session.IsAuthenticated ||
                t.Token.IsCancellationRequested) return false;
            t.Worker = true;
            StartReceiving(t);
            return true;
        }
    }

    internal void ReceiveBytes(Transfer t, long sequence, ReadOnlySpan<byte> data)
    {
        lock (t.Gate)
        {
            CheckLive(t);
            if (t.State == TransferState.Accepted && !t.Raw) StartReceiving(t);
            if (t.State != TransferState.Transferring || data.Length > t.Block)
                throw new InvalidDataException("Unexpected file chunk");
            t.Integrity.Add(sequence, data);
            t.Output!.Write(data);
            UpdateProgress(t);
        }
    }

    private void QueueVerification(Transfer t, long size, byte[] digest, long chunks)
    {
        if (t.State == TransferState.Accepted) StartReceiving(t);
        if (t.State != TransferState.Transferring) throw new InvalidDataException("Unexpected file completion");
        t.Worker = true;
        Transition(t, TransferState.Verifying);
        _ = Task.Run(() =>
        {
            try { VerifyAndSave(t, size, digest, chunks); }
            catch (Exception ex) { FailTransfer(t, ex); }
            finally { FinishWorker(t); }
        });
    }

    internal void VerifyAndSave(Transfer t, long size, byte[] digest, long? chunks = null)
    {
        string destination;
        lock (t.Gate)
        {
            CheckLive(t);
            if (t.Raw && t.State == TransferState.Transferring) Transition(t, TransferState.Verifying);
            if (t.State != TransferState.Verifying) throw new InvalidDataException("Unexpected file completion");
            t.Integrity.Verify(size, digest, chunks);
            t.Output!.Flush(flushToDisk: true);
            t.Output.Dispose();
            t.Output = null;
            CheckLive(t);
            destination = Publish(t);
            t.Part = null;
            End(t, TransferState.Completed);
        }
        Notify(t.Session, ResultMessage(t.Id, true, size: size, digest: digest), waitForSpace: true);
        FileReceived?.Invoke(this, destination);
    }

    private string Publish(Transfer t)
    {
        for (int index = 0; index < 10_000; index++)
        {
            var destination = Path.Combine(_folder, FileTransferPolicy.Candidate(t.Name, index));
            try { File.Move(t.Part!, destination, overwrite: false); return destination; }
            catch (IOException) when (File.Exists(destination) || Directory.Exists(destination)) { }
        }
        throw new IOException("Could not reserve a unique filename");
    }

    public void Cancel(string uiId)
    {
        Transfer? t;
        lock (_gate) t = _active.Values.FirstOrDefault(t => t.UiId == uiId);
        if (t is not null && End(t, TransferState.Cancelled, "Cancelled locally") && (t.Announced || !t.Sending))
            Notify(t.Session, CancelMessage(t, failed: false), waitForSpace: true);
    }

    internal void FailTransfer(Transfer t, Exception ex)
    {
        if (!End(t, TransferState.Failed, Failure(t, ex))) return;
        if (t.Sending)
        {
            if (t.Announced) Notify(t.Session, CancelMessage(t, true));
        }
        else Notify(t.Session, ResultMessage(t.Id, false, ErrorCode(ex)));
    }

    private static string Failure(Transfer t, Exception ex) => !t.Session.IsAuthenticated ? "Connection ended" :
        t.Token.IsCancellationRequested ? "Transfer timed out" :
        ex is InvalidDataException ? ex.Message : ErrorCode(ex) switch
        {
            "disk-space" => "Not enough disk space",
            "integrity" => "File data was incomplete or corrupt",
            _ => "File I/O or network failure"
        };

    private static string ErrorCode(Exception ex) => ex switch
    {
        IOException { HResult: unchecked((int)0x80070070) or unchecked((int)0x80070027) } => "disk-space",
        InvalidDataException or EndOfStreamException or CryptographicException => "integrity",
        _ => "storage"
    };

    private bool End(Transfer t, TransferState state, string? reason = null)
    {
        lock (t.Gate)
        {
            if (t.Terminal) return false;
            t.State = state;
            t.Expiration.Unregister();
            if (state == TransferState.Completed && t.Sending) t.Result.TrySetResult(true);
            else if (state != TransferState.Completed) t.Deadline.Cancel();
            t.Deadline.Dispose();
            try { t.Output?.Dispose(); }
            catch (IOException ex) { _log.Warning("File cleanup close failed ({ErrorType})", ex.GetType().Name); }
            t.Output = null;
            try { if (t.Part is not null) File.Delete(t.Part); }
            catch (Exception ex) { _log.Warning("Partial file cleanup failed ({ErrorType})", ex.GetType().Name); }
            t.Integrity.Dispose();
            Report(new TransferProgress(t.UiId, t.Name, t.Sending, t.Received, t.Size, state, reason));
            if (!t.Worker) Release(t);
            return true;
        }
    }

    internal void FinishWorker(Transfer t)
    {
        lock (t.Gate)
        {
            t.Worker = false;
            if (t.Terminal) Release(t);
        }
    }

    private void Release(Transfer t)
    {
        lock (_gate)
        {
            if (t.Released) return;
            t.Released = true;
            _active.Remove((t.Session, t.Id, t.Sending));
            if (!t.Sending) _reserved -= t.Size;
        }
    }

    private void StartReceiving(Transfer t)
    {
        lock (_gate) t.Pending = false;
        Transition(t, TransferState.Transferring);
    }

    private static void CheckLive(Transfer t)
    {
        t.Token.ThrowIfCancellationRequested();
        if (t.Terminal || !t.Session.IsAuthenticated) throw new IOException("Transfer session ended");
    }

    private void Transition(Transfer t, TransferState state)
    {
        t.State = state;
        t.Deadline.CancelAfter(_limits.Timeout);
        Report(new TransferProgress(t.UiId, t.Name, t.Sending, t.Received, t.Size, state));
    }

    private void UpdateProgress(Transfer t)
    {
        t.Deadline.CancelAfter(_limits.Timeout);
        t.Received = t.Integrity.Bytes;
        int percent = t.Size == 0 ? 0 : (int)(t.Received * 100 / t.Size);
        if (percent == t.LastPercent) return;
        t.LastPercent = percent;
        Report(new TransferProgress(t.UiId, t.Name, t.Sending, t.Received, t.Size, t.State));
    }

    private void Report(TransferProgress progress) => Progress?.Invoke(this, progress);

    private void Notify(PeerConnection session, Packet packet, bool waitForSpace = false)
    {
        if (!session.IsAuthenticated) return;
        var receipt = session.Enqueue(packet, waitForSpace);
        _ = LogReceiptAsync(receipt, packet.Type);
    }

    private async Task LogReceiptAsync(PacketSend receipt, string type)
    {
        var result = await receipt.Completion;
        if (result != SendStatus.Transmitted)
            _log.Debug("File control {Type} did not reach socket ({Status})", type, result);
    }

    private static string PeerFailure(string? reason) => reason switch
    {
        "disk-space" => "Not enough disk space",
        "busy" or "offer-limit" => "Receiver transfer capacity reached",
        "timeout" => "Receiver timed out",
        "integrity" => "Receiver rejected file size, sequence or checksum",
        "invalid-offer" => "Receiver rejected the file offer",
        "stream-unavailable" => "Receiver file listener unavailable",
        _ => "Receiver could not save the file"
    };

    private static Packet CancelMessage(Transfer t, bool failed) => Message(PacketType.FileCancel, t.Id, b =>
    {
        b["sending"] = t.Sending;
        b["failed"] = failed;
    });

    private static Packet ResultMessage(string id, bool ok, string? reason = null,
        long size = 0, byte[]? digest = null) => Message(PacketType.FileResult, id, b =>
    {
        b["ok"] = ok;
        if (ok)
        {
            b["size"] = size;
            b["sha256"] = Hex(digest!);
        }
        else b["reason"] = reason;
    });

    private static Packet Message(string type, string id, Action<JsonObject> build) => Packet.Create(type, b =>
    {
        b["transferId"] = id;
        build(b);
    });

    private static string Hex(byte[] data) => Convert.ToHexStringLower(data);
}
