using System.Text;
using Conduit.Core.Protocol;
using Conduit.Core.Security;

namespace Conduit.Core.Networking;

public enum SendStatus { Accepted, Transmitted, Rejected, Cancelled, Failed, Coalesced }

/// <summary>Admission plus eventual local write outcome. Transmission does not acknowledge remote delivery.</summary>
public sealed record PacketSend(SendStatus Admission, Task<SendStatus> Completion)
{
    internal static PacketSend Ended(SendStatus status) => new(status, Task.FromResult(status));
}

public readonly record struct SendQueueMetrics(int Depth, int Bytes, int PeakDepth, int PeakBytes,
    long Dropped, long Coalesced, long Failures, long WritesStarted, TimeSpan TotalWait, TimeSpan MaxWait);

/// <summary>Owns serialized packets from admission through completion, including bounded producer waiters.</summary>
internal sealed class OutgoingPackets(TimeProvider clock)
{
    private const int WaitingSlots = 4;
    private static readonly int[] Schedule = [0, 1, 0, 2, 0, 1, 0, 3, 0, 1, 0, 2, 0, 1, 0];
    private readonly Lane[] _lanes = [new(16, 256 * 1024), new(32, 256 * 1024),
        new(32, 1024 * 1024), new(16, 2 * 1024 * 1024)];
    private readonly object _gate = new();
    private readonly SemaphoreSlim _available = new(0, 1);
    private bool _closed;
    private bool _sealed;
    private int _next;
    private Entry? _writing;
    private int _depth, _bytes, _peakDepth, _peakBytes;
    private long _dropped, _coalesced, _failures, _writesStarted, _totalWaitTicks, _maxWaitTicks;

    private sealed class Lane(int capacity, int byteCapacity)
    {
        internal readonly int Capacity = capacity;
        internal readonly int ByteCapacity = byteCapacity;
        internal readonly LinkedList<Entry> Ready = new();
        internal readonly LinkedList<Entry> Waiting = new();
        internal int ReadyBytes, WaitingBytes;
    }

    internal sealed class Entry(byte[] data, int lane, string? key, long enqueuedAt, Action? starting)
    {
        internal readonly byte[] Data = data;
        internal readonly int Lane = lane;
        internal readonly string? Key = key;
        internal readonly long EnqueuedAt = enqueuedAt;
        internal readonly Action? Starting = starting;
        internal readonly TaskCompletionSource<SendStatus> Done = new(TaskCreationOptions.RunContinuationsAsynchronously);
        internal int Bytes => Data.Length + SessionCipher.Overhead + sizeof(int);
        internal PacketSend Receipt => new(SendStatus.Accepted, Done.Task);
    }

    internal SendQueueMetrics Metrics
    {
        get
        {
            lock (_gate) return new(_depth, _bytes, _peakDepth, _peakBytes, _dropped, _coalesced,
                _failures, _writesStarted, TimeSpan.FromTicks(_totalWaitTicks), TimeSpan.FromTicks(_maxWaitTicks));
        }
    }

    internal PacketSend Submit(Packet packet, bool waitForSpace = true, bool farewell = false, Action? starting = null) =>
        Submit(packet, waitForSpace, farewell, starting, out _);

    private PacketSend Submit(Packet packet, bool waitForSpace, bool farewell, Action? starting, out Entry? queued)
    {
        queued = null;
        lock (_gate)
        {
            if (_closed || _sealed) return PacketSend.Ended(SendStatus.Cancelled);
            if (farewell)
            {
                _sealed = true;
                Clear();
            }

            string json = packet.ToJson();
            int size = Encoding.UTF8.GetByteCount(json);
            string? key = PacketScheduling.ReplaceableKey(packet);
            int laneIndex = (int)PacketScheduling.Priority(packet.Type, size);
            var lane = _lanes[laneIndex];
            int bytes = size + SessionCipher.Overhead + sizeof(int);
            if (size > PacketScheduling.MaxOutgoingFrame - SessionCipher.Overhead || bytes > lane.ByteCapacity)
                return Reject(key);

            // Only replace a tail. An input press/release between two moves is an ordering barrier.
            var list = lane.Waiting.Count > 0 ? lane.Waiting : lane.Ready;
            var tail = list.Last?.Value;
            int listBytes = list == lane.Ready ? lane.ReadyBytes : lane.WaitingBytes;
            var writing = _writing?.Lane == laneIndex ? _writing : null;
            if (list == lane.Ready) listBytes += writing?.Bytes ?? 0;
            if (key is not null && tail?.Key == key && listBytes - tail.Bytes + bytes <= lane.ByteCapacity)
            {
                RemoveLast(lane, list, tail);
                queued = new Entry(Encoding.UTF8.GetBytes(json), laneIndex, key, clock.GetTimestamp(), starting);
                list.AddLast(queued);
                if (list == lane.Ready) lane.ReadyBytes += bytes;
                else lane.WaitingBytes += bytes;
                Account(queued);
                _coalesced++;
                tail.Done.TrySetResult(SendStatus.Coalesced);
                return queued.Receipt;
            }

            bool ready = lane.Waiting.Count == 0 && lane.Ready.Count + (writing is null ? 0 : 1) < lane.Capacity &&
                lane.ReadyBytes + (writing?.Bytes ?? 0) + bytes <= lane.ByteCapacity;
            if (!ready && (!waitForSpace || lane.Waiting.Count >= WaitingSlots || lane.WaitingBytes + bytes > lane.ByteCapacity))
                return Reject(key);

            var entry = new Entry(Encoding.UTF8.GetBytes(json), laneIndex, key, clock.GetTimestamp(), starting);
            queued = entry;
            if (ready)
            {
                lane.Ready.AddLast(entry);
                lane.ReadyBytes += bytes;
            }
            else
            {
                lane.Waiting.AddLast(entry);
                lane.WaitingBytes += bytes;
            }
            Account(entry);
            Signal();
            return entry.Receipt;
        }
    }

    internal async Task<SendStatus> SendAsync(Packet packet, CancellationToken ct, Action? starting = null)
    {
        if (ct.IsCancellationRequested) return SendStatus.Cancelled;
        var receipt = Submit(packet, true, false, starting, out var entry);
        try { return await receipt.Completion.WaitAsync(ct).ConfigureAwait(false); }
        catch (OperationCanceledException)
        {
            if (entry is not null) Cancel(entry);
            // Once writing starts, finish the frame and report its real outcome.
            return await receipt.Completion.ConfigureAwait(false);
        }
    }

    private PacketSend Reject(string? key)
    {
        if (key is not null) _dropped++;
        _failures++;
        return PacketSend.Ended(SendStatus.Rejected);
    }

    private void RemoveLast(Lane lane, LinkedList<Entry> list, Entry entry)
    {
        list.RemoveLast();
        if (list == lane.Ready) lane.ReadyBytes -= entry.Bytes;
        else lane.WaitingBytes -= entry.Bytes;
        Release(entry);
    }

    private void Cancel(Entry entry)
    {
        lock (_gate)
        {
            var lane = _lanes[entry.Lane];
            if (lane.Ready.Remove(entry)) lane.ReadyBytes -= entry.Bytes;
            else if (lane.Waiting.Remove(entry)) lane.WaitingBytes -= entry.Bytes;
            else return;
            Release(entry);
            entry.Done.TrySetResult(SendStatus.Cancelled);
            Promote(entry.Lane);
            Signal();
        }
    }

    private void Promote(int index)
    {
        var lane = _lanes[index];
        var writing = _writing?.Lane == index ? _writing : null;
        while (lane.Waiting.First?.Value is { } entry &&
            lane.Ready.Count + (writing is null ? 0 : 1) < lane.Capacity &&
            lane.ReadyBytes + (writing?.Bytes ?? 0) + entry.Bytes <= lane.ByteCapacity)
        {
            lane.Waiting.RemoveFirst();
            lane.WaitingBytes -= entry.Bytes;
            lane.Ready.AddLast(entry);
            lane.ReadyBytes += entry.Bytes;
        }
    }

    internal async Task<Entry?> TakeAsync(CancellationToken ct)
    {
        while (true)
        {
            lock (_gate)
            {
                if (_closed) return null;
                for (int i = 0; i < Schedule.Length; i++)
                {
                    int index = (_next + i) % Schedule.Length;
                    var lane = _lanes[Schedule[index]];
                    if (lane.Ready.First?.Value is not { } entry) continue;
                    _next = (index + 1) % Schedule.Length;
                    lane.Ready.RemoveFirst();
                    lane.ReadyBytes -= entry.Bytes;
                    _writing = entry;
                    long elapsed = clock.GetElapsedTime(entry.EnqueuedAt).Ticks;
                    _totalWaitTicks += elapsed;
                    _maxWaitTicks = Math.Max(_maxWaitTicks, elapsed);
                    _writesStarted++;
                    return entry;
                }
            }
            await _available.WaitAsync(ct).ConfigureAwait(false);
        }
    }

    internal void Complete(Entry entry, SendStatus status)
    {
        lock (_gate)
        {
            _writing = null;
            Release(entry);
            if (status == SendStatus.Failed) _failures++;
            entry.Done.TrySetResult(status);
            Promote(entry.Lane);
            Signal();
        }
    }

    internal void Close()
    {
        lock (_gate)
        {
            _closed = true;
            Clear();
            Signal();
        }
    }

    private void Clear()
    {
        foreach (var lane in _lanes)
        {
            foreach (var entry in lane.Ready.Concat(lane.Waiting))
            {
                Release(entry);
                entry.Done.TrySetResult(SendStatus.Cancelled);
            }
            lane.Ready.Clear();
            lane.Waiting.Clear();
            lane.ReadyBytes = lane.WaitingBytes = 0;
        }
    }

    private void Release(Entry entry) { _depth--; _bytes -= entry.Bytes; }
    private void Account(Entry entry)
    {
        _depth++;
        _bytes += entry.Bytes;
        _peakDepth = Math.Max(_peakDepth, _depth);
        _peakBytes = Math.Max(_peakBytes, _bytes);
    }
    private void Signal() { if (_available.CurrentCount == 0) _available.Release(); }
}
