using System.Globalization;
using System.IO;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json.Nodes;
using Conduit.Core.Protocol;

namespace Conduit.App.Services;

public enum TransferState { Offered, Accepted, Transferring, Verifying, Completed, Failed, Cancelled }

public sealed record FileTransferLimits(
    int Concurrent = 4,
    int PendingOffers = 4,
    int ChunkBytes = 64 * 1024,
    int BlockBytes = 1024 * 1024,
    long FileBytes = 64L * 1024 * 1024 * 1024,
    long BufferBytes = 20 * 1024 * 1024,
    int OffersPerSession = 4096,
    long FreeSpaceReserve = 16 * 1024 * 1024,
    TimeSpan? IdleTimeout = null)
{
    internal const int MaxChunk = 64 * 1024;
    internal const int MaxBlock = 1024 * 1024;
    internal const long MaxFile = 1024L * 1024 * 1024 * 1024;
    internal int BufferCost => 4 * (Math.Max(ChunkBytes, BlockBytes) + 4096);
    internal TimeSpan Timeout => IdleTimeout ?? TimeSpan.FromSeconds(30);

    internal void Validate()
    {
        if (Concurrent is < 1 or > 16 || PendingOffers < 1 || PendingOffers > Concurrent ||
            ChunkBytes is < 1024 or > MaxChunk || BlockBytes is < 1024 or > MaxBlock ||
            FileBytes is < 0 or > MaxFile || BufferBytes < BufferCost ||
            OffersPerSession is < 1 or > 16384 || FreeSpaceReserve < 0 ||
            Timeout <= TimeSpan.Zero || Timeout > TimeSpan.FromHours(1))
            throw new ArgumentOutOfRangeException(nameof(FileTransferLimits));
    }
}

internal static class FileTransferPolicy
{
    internal const long StreamThreshold = 1024 * 1024;
    internal static bool IsHex(string? value, int length) =>
        value?.Length == length && value.All(c => c is >= '0' and <= '9' or >= 'a' and <= 'f');

    internal static string? Text(Packet packet, string field) =>
        packet.Body[field] is JsonValue node && node.TryGetValue<string>(out var value) ? value : null;

    internal static long Number(Packet packet, string field) =>
        packet.Body[field] is JsonValue node && node.TryGetValue<long>(out var value) ? value : -1;

    internal static bool? Flag(Packet packet, string field) =>
        packet.Body[field] is JsonValue node && node.TryGetValue<bool>(out var value) ? value : null;

    internal static bool SafeName(string? name)
    {
        if (string.IsNullOrWhiteSpace(name) || name.Length > 200 || Encoding.UTF8.GetByteCount(name) > 200 ||
            name.EndsWith('.') || char.IsWhiteSpace(name[^1]) || char.IsWhiteSpace(name[0]) ||
            name.IndexOfAny(['/','\\',':','*','?','"','<','>','|']) >= 0 ||
            name.Any(c => char.IsControl(c) || c is '\u061c' or '\u200e' or '\u200f' or
                >= '\u202a' and <= '\u202e' or >= '\u2066' and <= '\u2069') ||
            name.EnumerateRunes().Any(r => r.Value == 0xfffd)) return false;
        var stem = name.Split('.', 2)[0].TrimEnd().ToUpperInvariant();
        return stem is not ("CON" or "PRN" or "AUX" or "NUL" or "CONIN$" or "CONOUT$") &&
            !(stem.Length == 4 && (stem.StartsWith("COM", StringComparison.Ordinal) ||
                stem.StartsWith("LPT", StringComparison.Ordinal)) && "0123456789¹²³".Contains(stem[3]));
    }

    internal static bool HasSpace(long available, long alreadyReserved, long size, long reserve) =>
        available >= reserve && available - reserve >= alreadyReserved &&
        available - reserve - alreadyReserved >= size;

    internal static long AvailableSpace(string directory)
    {
        if (!Path.EndsInDirectorySeparator(directory)) directory += Path.DirectorySeparatorChar;
        if (!GetDiskFreeSpaceEx(directory, out ulong available, out _, out _))
            throw new IOException("Could not check free space");
        return (long)Math.Min(available, (ulong)long.MaxValue);
    }

    [DllImport("kernel32.dll", EntryPoint = "GetDiskFreeSpaceExW", CharSet = CharSet.Unicode, ExactSpelling = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool GetDiskFreeSpaceEx(string directory, out ulong available, out ulong total, out ulong free);

    internal static string Candidate(string name, int index) => index == 0 ? name :
        string.Create(CultureInfo.InvariantCulture, $"{Path.GetFileNameWithoutExtension(name)} ({index}){Path.GetExtension(name)}");

    internal static byte[] DecodeChunk(string? encoded, int limit)
    {
        if (encoded is null || encoded.Length == 0 || encoded.Length > ((limit + 2) / 3) * 4)
            throw new InvalidDataException("Invalid file chunk length");
        byte[] bytes;
        try { bytes = Convert.FromBase64String(encoded); }
        catch (FormatException ex) { throw new InvalidDataException("Invalid file chunk encoding", ex); }
        if (bytes.Length is 0 || bytes.Length > limit || Convert.ToBase64String(bytes) != encoded)
            throw new InvalidDataException("Invalid file chunk encoding");
        return bytes;
    }
}

/// <summary>Tracks ordered bytes and a streaming digest for either file transport.</summary>
internal sealed class FileIntegrity(long declaredSize) : IDisposable
{
    private readonly IncrementalHash _hash = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
    internal long Bytes { get; private set; }
    internal long Sequence { get; private set; }

    internal void Add(long sequence, ReadOnlySpan<byte> data)
    {
        if (sequence != Sequence || data.Length == 0 || data.Length > declaredSize - Bytes)
            throw new InvalidDataException("Unexpected file sequence or size");
        _hash.AppendData(data);
        Bytes += data.Length;
        Sequence++;
    }

    internal byte[] Finish(long count, long? chunks = null)
    {
        if (count != declaredSize || Bytes != declaredSize || (chunks.HasValue && chunks != Sequence))
            throw new InvalidDataException("File size or chunk count mismatch");
        return _hash.GetHashAndReset();
    }

    internal void Verify(long count, ReadOnlySpan<byte> digest, long? chunks = null)
    {
        if (!CryptographicOperations.FixedTimeEquals(Finish(count, chunks), digest))
            throw new InvalidDataException("File checksum mismatch");
    }

    public void Dispose() => _hash.Dispose();
}
