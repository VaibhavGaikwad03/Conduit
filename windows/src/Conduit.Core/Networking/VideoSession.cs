using System.Buffers.Binary;
using System.Security.Cryptography;
using System.Text.Json.Nodes;
using Conduit.Core.Protocol;
using Conduit.Core.Security;

namespace Conduit.Core.Networking;

public enum VideoKind : byte { Webcam = 1, Screen = 2, Desktop = 3 }

/// <summary>Authorizes one dedicated TCP connection per request on this control session.</summary>
public sealed class VideoSession
{
    private readonly byte[] _root;
    private readonly object _gate = new();
    private readonly long[] _lastReceived = new long[4];
    private long _next;

    internal VideoSession(byte[] root, string deviceId, CancellationToken closed)
    {
        _root = root;
        DeviceId = deviceId;
        Closed = closed;
    }

    public CancellationToken Closed { get; }
    public string DeviceId { get; }

    internal VideoRequest Create(VideoKind kind)
    {
        var id = RandomNumberGenerator.GetBytes(16);
        BinaryPrimitives.WriteInt64BigEndian(id, Interlocked.Increment(ref _next));
        return new VideoRequest(this, kind, id, sending: false);
    }

    public VideoRequest? Accept(VideoKind kind, Packet packet)
    {
        var text = ReadStreamId(packet);
        if (Closed.IsCancellationRequested || text?.Length != 32 ||
            text.Any(c => c is not (>= '0' and <= '9' or >= 'a' and <= 'f'))) return null;
        byte[] id = Convert.FromHexString(text);
        var serial = BinaryPrimitives.ReadInt64BigEndian(id);
        lock (_gate)
        {
            if (serial <= _lastReceived[(int)kind]) return null;
            _lastReceived[(int)kind] = serial;
        }
        return new VideoRequest(this, kind, id, sending: true);
    }

    internal byte[] Derive(ReadOnlySpan<byte> label, VideoKind kind, byte[] id) =>
        CryptoService.DeriveSessionKey(_root, label, [(byte)kind, .. id]);

    internal static string? ReadStreamId(Packet packet) =>
        packet.Body["streamId"] is JsonValue value && value.TryGetValue<string>(out var id) ? id : null;
}

public sealed class VideoRequest
{
    internal static readonly TimeSpan Lifetime = TimeSpan.FromSeconds(60);
    private readonly TimeProvider _clock;
    private readonly long _created;
    private int _claimed;

    internal VideoRequest(VideoSession session, VideoKind kind, byte[] id, bool sending,
        TimeProvider? clock = null)
    {
        Session = session;
        Kind = kind;
        Id = id;
        Sending = sending;
        _clock = clock ?? TimeProvider.System;
        _created = _clock.GetTimestamp();
        StreamId = Convert.ToHexStringLower(id);
    }

    public VideoSession Session { get; }
    public VideoKind Kind { get; }
    public string StreamId { get; }
    internal bool Sending { get; }
    internal byte[] Id { get; }
    internal TimeSpan Remaining => Lifetime - _clock.GetElapsedTime(_created);
    internal bool TryClaim() => Remaining > TimeSpan.Zero && !Session.Closed.IsCancellationRequested &&
        Interlocked.CompareExchange(ref _claimed, 1, 0) == 0;

    public bool Matches(VideoSession? session, Packet packet) =>
        ReferenceEquals(Session, session) && VideoSession.ReadStreamId(packet) == StreamId;
}
