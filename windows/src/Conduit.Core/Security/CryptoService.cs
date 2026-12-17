using System.Security.Cryptography;

namespace Conduit.Core.Security;

/// <summary>
/// Handles the per-device key pair and per-session symmetric encryption.
///
/// Key exchange:  ECDH over NIST P-256 (built into .NET and Android's java.security).
/// Session cipher: AES-256-GCM with keys bound to the handshake transcript.
///
/// Public keys are exchanged as base64 SubjectPublicKeyInfo (X.509) DER, which is the
/// same encoding Android produces via X509EncodedKeySpec — so both sides interop.
/// </summary>
public sealed class CryptoService
{
    private readonly ECDiffieHellman _ecdh;

    public CryptoService() : this(ECDiffieHellman.Create(ECCurve.NamedCurves.nistP256))
    {
    }

    private CryptoService(ECDiffieHellman ecdh) => _ecdh = ecdh;

    internal static CryptoService ImportIdentity(ReadOnlySpan<byte> privateKey)
    {
        var ecdh = ECDiffieHellman.Create();
        try
        {
            ecdh.ImportPkcs8PrivateKey(privateKey, out int read);
            if (read != privateKey.Length || ecdh.ExportParameters(false).Curve.Oid.Value != "1.2.840.10045.3.1.7")
                throw new CryptographicException("Invalid P-256 identity");
            return new CryptoService(ecdh);
        }
        catch
        {
            ecdh.Dispose();
            throw;
        }
    }

    internal byte[] ExportIdentity() => _ecdh.ExportPkcs8PrivateKey();

    /// <summary>Our public key, base64 SubjectPublicKeyInfo, to send in the identity packet.</summary>
    public string PublicKeyBase64 => Convert.ToBase64String(_ecdh.ExportSubjectPublicKeyInfo());

    internal byte[] DeriveSharedKey(string peerPublicKeyB64)
    {
        if (peerPublicKeyB64.Length != 124)
            throw new CryptographicException("Invalid P-256 public key encoding");
        byte[] encoded = Convert.FromBase64String(peerPublicKeyB64);
        if (Convert.ToBase64String(encoded) != peerPublicKeyB64)
            throw new CryptographicException("Invalid P-256 public key encoding");

        using var peer = ECDiffieHellman.Create();
        peer.ImportSubjectPublicKeyInfo(encoded, out int bytesRead);
        if (bytesRead != encoded.Length || peer.ExportParameters(false).Curve.Oid.Value != "1.2.840.10045.3.1.7"
            || !peer.ExportSubjectPublicKeyInfo().AsSpan().SequenceEqual(encoded))
            throw new CryptographicException("Invalid P-256 public key");

        using var peerKey = peer.PublicKey;
        return _ecdh.DeriveKeyFromHash(peerKey, HashAlgorithmName.SHA256);
    }

    internal static byte[] DeriveSessionKey(byte[] sharedKey, ReadOnlySpan<byte> label, byte[] transcriptHash)
    {
        // SP 800-108 counter-mode KDF with HMAC-SHA256 (one 256-bit output block).
        return SP800108HmacCounterKdf.DeriveBytes(sharedKey, HashAlgorithmName.SHA256, label, transcriptHash, 32);
    }
}

/// <summary>AES-256-GCM framing used for every post-handshake payload: nonce(12) || ct || tag(16).</summary>
public sealed class SessionCipher
{
    private const int NonceSize = 12;
    private const int TagSize = 16;
    internal const int Overhead = NonceSize + TagSize;
    private readonly byte[] _key;

    public SessionCipher(byte[] key)
    {
        if (key.Length != 32) throw new ArgumentException("Key must be 32 bytes", nameof(key));
        _key = key;
    }

    public byte[] Encrypt(byte[] plaintext)
    {
        var nonce = RandomNumberGenerator.GetBytes(NonceSize);
        var ct = new byte[plaintext.Length];
        var tag = new byte[TagSize];
        using var gcm = new AesGcm(_key, TagSize);
        gcm.Encrypt(nonce, plaintext, ct, tag);

        var output = new byte[NonceSize + ct.Length + TagSize];
        Buffer.BlockCopy(nonce, 0, output, 0, NonceSize);
        Buffer.BlockCopy(ct, 0, output, NonceSize, ct.Length);
        Buffer.BlockCopy(tag, 0, output, NonceSize + ct.Length, TagSize);
        return output;
    }

    public byte[] Decrypt(byte[] frame)
    {
        if (frame.Length < NonceSize + TagSize)
            throw new CryptographicException("Frame too short");

        var nonce = new byte[NonceSize];
        var tag = new byte[TagSize];
        int ctLen = frame.Length - NonceSize - TagSize;
        var ct = new byte[ctLen];

        Buffer.BlockCopy(frame, 0, nonce, 0, NonceSize);
        Buffer.BlockCopy(frame, NonceSize, ct, 0, ctLen);
        Buffer.BlockCopy(frame, NonceSize + ctLen, tag, 0, TagSize);

        var plaintext = new byte[ctLen];
        using var gcm = new AesGcm(_key, TagSize);
        gcm.Decrypt(nonce, ct, tag, plaintext);
        return plaintext;
    }
}
