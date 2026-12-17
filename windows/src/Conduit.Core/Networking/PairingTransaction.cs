using System.Buffers.Binary;
using System.Globalization;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json.Nodes;
using Conduit.Core.Protocol;

namespace Conduit.Core.Networking;

internal enum PairingOutcome { Pending, Ignored, Cancelled, Confirmed }

internal readonly record struct PairingUpdate(Packet? Reply = null, string? Code = null,
    PairingOutcome Outcome = PairingOutcome.Pending);

/// <summary>Numeric comparison for one confirmed handshake and one pairing request.</summary>
internal sealed class PairingTransaction(string id, bool initiator, byte[] key, long now)
{
    internal const int LifetimeMs = 60_000;
    private enum Stage { Commitment, Nonce, Confirmation, Finalization, Ended }
    private Stage _stage = initiator ? Stage.Commitment : Stage.Nonce;
    private readonly byte[] _nonce = RandomNumberGenerator.GetBytes(32);
    private byte[]? _commitment;
    private bool _localAccepted;
    private bool _remoteAccepted;

    public long Deadline { get; } = now + LifetimeMs;
    public string Id { get; } = id;
    public bool HasExpired(long now) => now >= Deadline;

    public static bool IsRequestId(string id) =>
        id.Length == 32 && id.All(c => char.IsAsciiDigit(c) || c is >= 'a' and <= 'f');

    public Packet Commit() => Message(PacketType.PairCommit, b =>
        b["commitment"] = Convert.ToBase64String(Commitment(_nonce)));

    public PairingUpdate Receive(Packet packet, long now)
    {
        if (_stage == Stage.Ended || StringField(packet, "requestId") != Id)
            return new(Outcome: PairingOutcome.Ignored);
        if (HasExpired(now)) return Cancel();

        switch (packet.Type)
        {
            case PacketType.PairCancel:
                _stage = Stage.Ended;
                return new(Outcome: PairingOutcome.Cancelled);
            case PacketType.PairCommit when _stage == Stage.Commitment:
                _commitment = ReadFixedBytes(packet, "commitment");
                if (_commitment is null) return Cancel();
                _stage = Stage.Nonce;
                return new(Reply: Reveal());
            case PacketType.PairNonce when _stage == Stage.Nonce:
                var remoteNonce = ReadFixedBytes(packet, "nonce");
                if (remoteNonce is null || (initiator &&
                    !CryptographicOperations.FixedTimeEquals(_commitment!, Commitment(remoteNonce))))
                    return Cancel();
                _stage = Stage.Confirmation;
                var code = initiator ? ComputeCode(key, Id, _nonce, remoteNonce) :
                    ComputeCode(key, Id, remoteNonce, _nonce);
                return new(Reply: initiator ? null : Reveal(), Code: code);
            case PacketType.PairResponse when _stage == Stage.Confirmation && !_remoteAccepted &&
                                              (!initiator || _localAccepted):
                if (packet.Body["accepted"] is not JsonValue accepted || !accepted.TryGetValue<bool>(out var value))
                    return new(Outcome: PairingOutcome.Ignored);
                if (!value)
                {
                    _stage = Stage.Ended;
                    return new(Outcome: PairingOutcome.Cancelled);
                }
                _remoteAccepted = true;
                return ReadyToFinalize();
            case PacketType.PairFinalize when _stage == Stage.Finalization:
                _stage = Stage.Ended;
                return new(Reply: initiator ? null : Message(PacketType.PairFinalize), Outcome: PairingOutcome.Confirmed);
            default:
                return new(Outcome: PairingOutcome.Ignored);
        }
    }

    public PairingUpdate Respond(bool accepted, long now)
    {
        if (_stage != Stage.Confirmation || _localAccepted)
            return new(Outcome: PairingOutcome.Ignored);
        if (HasExpired(now) || !accepted) return Cancel();
        _localAccepted = true;
        return initiator ? new(Reply: Approval()) : ReadyToFinalize();
    }

    public PairingUpdate Cancel()
    {
        _stage = Stage.Ended;
        return new(Reply: Message(PacketType.PairCancel), Outcome: PairingOutcome.Cancelled);
    }

    private PairingUpdate ReadyToFinalize()
    {
        if (!_localAccepted || !_remoteAccepted) return new();
        _stage = Stage.Finalization;
        return new(Reply: initiator ? Message(PacketType.PairFinalize) : Approval());
    }

    private Packet Approval() => Message(PacketType.PairResponse, b => b["accepted"] = true);

    private Packet Reveal() => Message(PacketType.PairNonce, b => b["nonce"] = Convert.ToBase64String(_nonce));

    private Packet Message(string type, Action<JsonObject>? build = null) => Packet.Create(type, b =>
    {
        b["requestId"] = Id;
        build?.Invoke(b);
    });

    internal static string? StringField(Packet packet, string field) =>
        packet.Body[field] is JsonValue value && value.TryGetValue<string>(out var text) ? text : null;

    private static byte[]? ReadFixedBytes(Packet packet, string field)
    {
        string? text = StringField(packet, field);
        if (text?.Length != 44) return null;
        var bytes = new byte[32];
        return Convert.TryFromBase64String(text, bytes, out int size) && size == bytes.Length &&
               Convert.ToBase64String(bytes) == text ? bytes : null;
    }

    internal static byte[] ComputeCommitment(byte[] key, string id, byte[] nonce) =>
        HMACSHA256.HashData(key.AsSpan(), [.. "Conduit responder commitment"u8, .. Encoding.ASCII.GetBytes(id), .. nonce]);

    private byte[] Commitment(byte[] nonce) => ComputeCommitment(key, Id, nonce);

    internal static string ComputeCode(byte[] key, string id, byte[] initiatorNonce, byte[] responderNonce)
    {
        byte[] digest = HMACSHA256.HashData(key.AsSpan(),
            [.. "Conduit numeric comparison"u8, .. Encoding.ASCII.GetBytes(id), .. initiatorNonce, .. responderNonce]);
        return (BinaryPrimitives.ReadUInt64BigEndian(digest) % 1_000_000).ToString("D6", CultureInfo.InvariantCulture);
    }
}
