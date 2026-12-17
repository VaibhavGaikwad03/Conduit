using System.Buffers.Binary;
using System.Collections.Concurrent;
using System.Text;
using Conduit.Core.Networking;
using Conduit.Core.Protocol;
using Xunit;
using Xunit.Abstractions;

namespace Conduit.Core.Tests;

public sealed class PacketQueueTests(ITestOutputHelper output)
{
    [Fact]
    public async Task ConcurrentFloodBoundsPacketCountAndBytesAndReleasesEveryAcceptedSend()
    {
        var countQueue = new OutgoingPackets(TimeProvider.System);
        var tiny = Packet.Create(PacketType.FileChunk);
        var countResults = new ConcurrentBag<PacketSend>();
        Parallel.For(0, 256, _ => countResults.Add(countQueue.Submit(tiny)));
        Assert.Equal(20, countResults.Count(result => result.Admission == SendStatus.Accepted));
        Assert.Equal(20, countQueue.Metrics.PeakDepth);

        var byteQueue = new OutgoingPackets(TimeProvider.System);
        var data = new string('x', 600 * 1024);
        var big = Packet.Create(PacketType.FileChunk, b => b["data"] = data);
        var byteResults = new ConcurrentBag<PacketSend>();
        Parallel.For(0, 48, _ => byteResults.Add(byteQueue.Submit(big)));
        var held = byteQueue.Metrics;
        Assert.Equal(6, held.Depth);
        Assert.Equal(6, byteResults.Count(result => result.Admission == SendStatus.Accepted));
        Assert.InRange(held.PeakBytes, 6 * data.Length, 4 * 1024 * 1024);
        Assert.Equal(42, held.Failures);
        var oversized = Packet.Create(PacketType.FileChunk, b => b["data"] = new string('x', 1024 * 1024));
        Assert.Equal(SendStatus.Rejected, byteQueue.Submit(oversized).Admission);
        output.WriteLine($"Blocked queue flood: {held.PeakDepth} accepted large packets, {held.PeakBytes} wire bytes retained, {held.Failures} rejected.");

        foreach (var (queue, results) in new[] { (countQueue, countResults), (byteQueue, byteResults) })
        {
            queue.Close();
            Assert.Equal(0, queue.Metrics.Bytes);
            foreach (var result in results)
                Assert.Equal(result.Admission == SendStatus.Accepted ? SendStatus.Cancelled : SendStatus.Rejected,
                    await result.Completion.WaitAsync(TimeSpan.FromSeconds(2)));
        }
        var reconnected = new OutgoingPackets(TimeProvider.System);
        Assert.Equal(0, reconnected.Metrics.Depth);
        Assert.Equal(SendStatus.Cancelled, countQueue.Submit(tiny).Admission);
    }

    [Fact]
    public async Task WeightedSchedulingPreservesFileAndInputOrderAndMakesProgressInEveryLane()
    {
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(2));
        var clock = new TestClock();
        var queue = new OutgoingPackets(clock);
        foreach (var type in new[] { PacketType.FileOffer, PacketType.FileChunk, PacketType.FileComplete })
            queue.Submit(Packet.Create(type));
        foreach (var action in new[] { "down", "move", "up" }) queue.Submit(Input(action));
        for (int i = 0; i < 8; i++) queue.Submit(Packet.Create(PacketType.Ping));
        queue.Submit(Packet.Create(PacketType.Notification));
        queue.Submit(Packet.Create(PacketType.Clipboard));

        clock.Milliseconds = 10;
        var read = new List<Packet>();
        while (queue.Metrics.Depth > 0)
        {
            var entry = Assert.IsType<OutgoingPackets.Entry>(await queue.TakeAsync(timeout.Token));
            read.Add(Packet.FromJson(Encoding.UTF8.GetString(entry.Data)));
            queue.Complete(entry, SendStatus.Transmitted);
        }
        Assert.Equal(PacketType.Ping, read[0].Type);
        Assert.Equal(PacketType.PcInput, read[1].Type);
        Assert.Equal(PacketType.FileOffer, read[7].Type);
        Assert.Equal(new[] { "down", "move", "up" }, read.Where(p => p.Type == PacketType.PcInput).Select(p => p.GetString("action")));
        Assert.Equal(new[] { PacketType.FileOffer, PacketType.FileChunk, PacketType.FileComplete },
            read.Where(p => PacketScheduling.Priority(p.Type, 0) == PacketPriority.Bulk).Select(p => p.Type));
        Assert.Equal(TimeSpan.FromMilliseconds(10), queue.Metrics.MaxWait);
        Assert.Equal(TimeSpan.FromMilliseconds(160), queue.Metrics.TotalWait);
    }

    [Fact]
    public async Task OnlySupersededSnapshotsAndConsecutiveAbsoluteMovesAreCoalesced()
    {
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(2));
        var queue = new OutgoingPackets(TimeProvider.System);
        var battery = queue.Submit(Packet.Create(PacketType.Battery, b => b["level"] = 20));
        queue.Submit(Packet.Create(PacketType.Battery, b => b["level"] = 80));
        queue.Submit(Input("down"));
        var replaced = queue.Submit(Input("moveabs", 1));
        var kept = queue.Submit(Input("moveabs", 2));
        queue.Submit(Input("up"));
        queue.Submit(Input("moveabs", 3));
        queue.Submit(Input("move", 4));
        queue.Submit(Input("move", -2));
        Assert.Equal(SendStatus.Coalesced, await battery.Completion);
        Assert.Equal(SendStatus.Coalesced, await replaced.Completion);
        Assert.False(kept.Completion.IsCompleted);

        var values = new List<int>();
        while (queue.Metrics.Depth > 0)
        {
            var entry = (await queue.TakeAsync(timeout.Token))!;
            var packet = Packet.FromJson(Encoding.UTF8.GetString(entry.Data));
            if (packet.Type == PacketType.PcInput) values.Add(packet.GetInt("value"));
            else Assert.Equal(80, packet.GetInt("level"));
            queue.Complete(entry, SendStatus.Transmitted);
        }
        Assert.Equal(new[] { 0, 2, 0, 3, 4, -2 }, values);
        Assert.Equal(SendStatus.Transmitted, await kept.Completion);
        Assert.Equal(2, queue.Metrics.Coalesced);
    }

    [Fact]
    public async Task WaitingProducerCanCancelAndLaterReliablePacketsRemainOrdered()
    {
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(2));
        var queue = new OutgoingPackets(TimeProvider.System);
        Packet Chunk(int seq) => Packet.Create(PacketType.FileChunk, b => b["seq"] = seq);
        for (int i = 0; i < 16; i++) queue.Submit(Chunk(i));
        using var producer = new CancellationTokenSource();
        var cancelled = queue.SendAsync(Chunk(16), producer.Token);
        var waiting = queue.SendAsync(Chunk(17), timeout.Token);
        Assert.Equal(18, queue.Metrics.Depth);
        Assert.False(waiting.IsCompleted);
        producer.Cancel();
        Assert.Equal(SendStatus.Cancelled, await cancelled);
        for (int i = 0; i < 17; i++)
        {
            var entry = (await queue.TakeAsync(timeout.Token))!;
            Assert.Equal(i == 16 ? 17 : i, Packet.FromJson(Encoding.UTF8.GetString(entry.Data)).GetInt("seq"));
            queue.Complete(entry, i == 16 ? SendStatus.Failed : SendStatus.Transmitted);
        }
        Assert.Equal(SendStatus.Failed, await waiting);
        Assert.Equal(1, queue.Metrics.Failures);
        Assert.Equal(0, queue.Metrics.Bytes);
    }

    [Theory]
    [InlineData(0u)]
    [InlineData(65537u)]
    [InlineData(uint.MaxValue)]
    public async Task InvalidLengthIsRejectedFromTheHeaderAlone(uint declared)
    {
        byte[] header = new byte[4];
        BinaryPrimitives.WriteUInt32BigEndian(header, declared);
        using var stream = new MemoryStream(header);
        await Assert.ThrowsAsync<InvalidDataException>(() => FrameCodec.ReadFrameAsync(stream, default, 65536, 29));
        Assert.Equal(4, stream.Position);
    }

    private static Packet Input(string action, int value = 0) => Packet.Create(PacketType.PcInput, b =>
    {
        b["action"] = action;
        b["value"] = value;
    });

    private sealed class TestClock : TimeProvider
    {
        internal long Milliseconds;
        public override long TimestampFrequency => 1000;
        public override long GetTimestamp() => Milliseconds;
    }
}
