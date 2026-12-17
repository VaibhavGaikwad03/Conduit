using System.Security.Cryptography;
using Conduit.Core.Networking;
using Conduit.Core.Protocol;
using Conduit.Core.Security;
using Xunit;

namespace Conduit.Core.Tests;

public sealed class PairingTransactionTests
{
    private const string RequestId = "0123456789abcdef0123456789abcdef";
    private static readonly byte[] SharedKey = Bytes(0);

    [Fact]
    public void NumericComparisonVectorBindsTheHandshakeIdentity()
    {
        byte[] key = PairingKey("""{"deviceId":"android-fixture","publicKey":"fixture-key-b"}"""u8);
        byte[] changed = PairingKey("""{"deviceId":"other-fixture","publicKey":"fixture-key-b"}"""u8);
        Assert.Equal("AEA45491C7B39AA4104D68641F707036B352A1B4CCF33EA17F62F249FC626CF3",
            Convert.ToHexString(PairingTransaction.ComputeCommitment(key, RequestId, Bytes(64))));
        Assert.Equal("156341", PairingTransaction.ComputeCode(key, RequestId, Bytes(32), Bytes(64)));
        Assert.Equal("813146", PairingTransaction.ComputeCode(changed, RequestId, Bytes(32), Bytes(64)));
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public void BothApprovalsAndFinalAcknowledgmentAreRequired(bool responderApprovesFirst)
    {
        var (initiator, responder) = AtComparison();
        if (responderApprovesFirst)
            Assert.Null(responder.Respond(true, 1).Reply);

        var initiatorApproval = initiator.Respond(true, 1);
        Assert.Equal(PairingOutcome.Pending, initiatorApproval.Outcome);
        var responderApproval = responder.Receive(initiatorApproval.Reply!, 2);
        if (!responderApprovesFirst)
        {
            Assert.Null(responderApproval.Reply);
            Assert.Equal(PairingOutcome.Ignored, responder.Receive(Message(PacketType.PairFinalize), 2).Outcome);
            responderApproval = responder.Respond(true, 3);
        }

        Assert.Equal(PairingOutcome.Pending, responderApproval.Outcome);
        var finalize = initiator.Receive(responderApproval.Reply!, 4);
        Assert.Equal(PacketType.PairFinalize, finalize.Reply!.Type);
        Assert.Equal(PairingOutcome.Ignored, initiator.Receive(responderApproval.Reply!, 4).Outcome);
        var acknowledgment = responder.Receive(finalize.Reply, 5);
        Assert.Equal(PairingOutcome.Confirmed, acknowledgment.Outcome);
        Assert.Equal(PairingOutcome.Confirmed, initiator.Receive(acknowledgment.Reply!, 6).Outcome);
        Assert.Equal(PairingOutcome.Ignored, initiator.Receive(acknowledgment.Reply!, 7).Outcome);
        Assert.Equal(PairingOutcome.Ignored, responder.Receive(finalize.Reply, 7).Outcome);
    }

    [Fact]
    public void ExpiredCanceledAndMismatchedMessagesCannotCompletePairing()
    {
        var (initiator, responder) = AtComparison();
        var unsolicited = Message(PacketType.PairResponse);
        Assert.Equal(PairingOutcome.Ignored, initiator.Receive(unsolicited, 1).Outcome);
        Assert.Equal(PairingOutcome.Ignored,
            responder.Receive(Message(PacketType.PairCancel, new string('a', 32)), 1).Outcome);

        var approval = initiator.Respond(true, 2).Reply!;
        var cancellation = responder.Respond(false, 3);
        Assert.Equal(PairingOutcome.Cancelled, initiator.Receive(cancellation.Reply!, 4).Outcome);
        Assert.Equal(PairingOutcome.Ignored, responder.Receive(approval, 5).Outcome);
        Assert.Equal(PairingOutcome.Ignored, responder.Respond(true, 5).Outcome);

        (initiator, responder) = AtComparison();
        approval = initiator.Respond(true, PairingTransaction.LifetimeMs - 1).Reply!;
        Assert.Equal(PairingOutcome.Cancelled, responder.Receive(approval, PairingTransaction.LifetimeMs).Outcome);
        Assert.Equal(PairingOutcome.Cancelled, initiator.Receive(unsolicited, PairingTransaction.LifetimeMs).Outcome);
    }

    [Fact]
    public void InvalidCommitmentOpeningNeverDisplaysCode()
    {
        var initiator = new PairingTransaction(RequestId, true, SharedKey, 0);
        var responder = new PairingTransaction(RequestId, false, SharedKey, 0);
        var reveal = initiator.Receive(responder.Commit(), 0).Reply!;
        var reply = responder.Receive(reveal, 0).Reply!;
        reply.Body["nonce"] = Convert.ToBase64String(Bytes(0));
        var rejected = initiator.Receive(reply, 0);
        Assert.Null(rejected.Code);
        Assert.Equal(PairingOutcome.Cancelled, rejected.Outcome);
    }

    [Fact]
    public void FinalizationAfterTheDeadlineIsRejectedEvenWithBothApprovals()
    {
        var (initiator, responder) = AtComparison();
        var approval = responder.Receive(initiator.Respond(true, 1).Reply!, 2);
        Assert.Null(approval.Reply);
        var finalize = initiator.Receive(responder.Respond(true, 3).Reply!, 4);
        var expired = responder.Receive(finalize.Reply!, PairingTransaction.LifetimeMs);
        Assert.Equal(PairingOutcome.Cancelled, expired.Outcome);
        Assert.Equal(PacketType.PairCancel, expired.Reply!.Type);
        Assert.Equal(PairingOutcome.Cancelled, initiator.Receive(expired.Reply, PairingTransaction.LifetimeMs).Outcome);
    }

    private static (PairingTransaction, PairingTransaction) AtComparison()
    {
        var initiator = new PairingTransaction(RequestId, true, SharedKey, 0);
        var responder = new PairingTransaction(RequestId, false, SharedKey, 0);
        var initiatorNonce = initiator.Receive(responder.Commit(), 0);
        Assert.Null(initiatorNonce.Code);
        var responderNonce = responder.Receive(initiatorNonce.Reply!, 0);
        var comparison = initiator.Receive(responderNonce.Reply!, 0);
        Assert.Matches("^[0-9]{6}$", comparison.Code!);
        Assert.Equal(comparison.Code, responderNonce.Code);
        Assert.Null(responderNonce.Reply!.Body["code"]);
        return (initiator, responder);
    }

    private static Packet Message(string type, string id = RequestId) => Packet.Create(type, body =>
    {
        body["requestId"] = id;
        if (type == PacketType.PairResponse) body["accepted"] = true;
    });

    private static byte[] PairingKey(ReadOnlySpan<byte> serverIdentity)
    {
        byte[] local = SHA256.HashData("""{"deviceId":"windows-fixture","publicKey":"fixture-key-a"}"""u8);
        byte[] remote = SHA256.HashData(serverIdentity);
        byte[] transcript = SHA256.HashData([.. local, .. remote]);
        return CryptoService.DeriveSessionKey(SharedKey, "Conduit/3 pairing"u8, transcript);
    }

    private static byte[] Bytes(int first) => Enumerable.Range(first, 32).Select(x => (byte)x).ToArray();
}
