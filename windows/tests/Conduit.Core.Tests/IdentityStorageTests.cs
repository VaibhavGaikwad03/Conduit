using System.Security.Cryptography;
using System.Text.Json;
using System.Text.Json.Nodes;
using Conduit.Core.Models;
using Conduit.Core.Security;
using Conduit.Core.Storage;
using Xunit;

namespace Conduit.Core.Tests;

public sealed class IdentityStorageTests : IDisposable
{
    private readonly string _directory = Path.Combine(Path.GetTempPath(), "ConduitIdentity-" + Guid.NewGuid().ToString("N"));
    private string ConfigPath => Path.Combine(_directory, "config.json");

    [Fact]
    public void MigratesLegacyKeyAndPreservesIdentityAndPeerPinOnRestart()
    {
        if (!OperatingSystem.IsWindows()) return;
        var legacy = new CryptoService();
        var peer = new CryptoService();
        WriteLegacy(legacy, peer);

        var migrated = new AppStore(ConfigPath).Load();
        var restarted = new AppStore(ConfigPath).Load();
        Assert.Equal("legacy-id", restarted.Config.DeviceId);
        Assert.Equal("Legacy PC", restarted.Config.DeviceName);
        Assert.Equal(legacy.PublicKeyBase64, migrated.Identity.PublicKeyBase64);
        Assert.Equal(legacy.PublicKeyBase64, restarted.Identity.PublicKeyBase64);
        Assert.Equal(peer.PublicKeyBase64, restarted.GetPaired("peer-id")?.PublicKey);
        Assert.Equal(peer.DeriveSharedKey(legacy.PublicKeyBase64), restarted.Identity.DeriveSharedKey(peer.PublicKeyBase64));
        AssertProtectedConfig();
    }

    [Fact]
    public void CreatesProtectedIdentityAndRestartsWithSameKey()
    {
        if (!OperatingSystem.IsWindows()) return;
        var first = new AppStore(ConfigPath).Load();
        var restarted = new AppStore(ConfigPath).Load();
        Assert.Equal(first.Config.DeviceId, restarted.Config.DeviceId);
        Assert.Equal(first.Identity.PublicKeyBase64, restarted.Identity.PublicKeyBase64);
        AssertProtectedConfig();
    }

    [Theory]
    [InlineData("missing")]
    [InlineData("corrupt")]
    [InlineData("wrong-id")]
    public void FailsClosedForUnavailableProtectedKey(string fault)
    {
        if (!OperatingSystem.IsWindows()) return;
        new AppStore(ConfigPath).Load();
        var config = JsonNode.Parse(File.ReadAllText(ConfigPath))!.AsObject();
        switch (fault)
        {
            case "missing":
                config.Remove("ProtectedPrivateKey");
                break;
            case "corrupt":
                config["ProtectedPrivateKey"] = "AAAA";
                break;
            case "wrong-id":
                config["DeviceId"] = "different-id";
                break;
        }
        var original = config.ToJsonString();
        File.WriteAllText(ConfigPath, original);

        Assert.Throws<IdentityStorageException>(() => new AppStore(ConfigPath).Load());
        Assert.True(File.ReadAllText(ConfigPath) == original);
    }

    [Fact]
    public void LeavesLegacyConfigIntactWhenMigrationCannotCommit()
    {
        if (!OperatingSystem.IsWindows()) return;
        var legacy = new CryptoService();
        WriteLegacy(legacy, new CryptoService());
        var original = File.ReadAllText(ConfigPath);
        using (var locked = File.Open(ConfigPath, FileMode.Open, FileAccess.Read, FileShare.Read))
        {
            Assert.Throws<IdentityStorageException>(() => new AppStore(ConfigPath).Load());
            Assert.True(File.ReadAllText(ConfigPath) == original);
        }

        Assert.Equal(legacy.PublicKeyBase64, new AppStore(ConfigPath).Load().Identity.PublicKeyBase64);
        AssertProtectedConfig();
    }

    private void WriteLegacy(CryptoService legacy, CryptoService peer)
    {
        Directory.CreateDirectory(_directory);
        byte[] privateKey = legacy.ExportIdentity();
        try
        {
            File.WriteAllText(ConfigPath, JsonSerializer.Serialize(new
            {
                DeviceId = "legacy-id",
                DeviceName = "Legacy PC",
                PrivateKey = Convert.ToBase64String(privateKey),
                PairedDevices = new[] { new PairedDevice
                {
                    DeviceId = "peer-id", Name = "Peer", PublicKey = peer.PublicKeyBase64
                } }
            }));
        }
        finally { CryptographicOperations.ZeroMemory(privateKey); }
    }

    private void AssertProtectedConfig()
    {
        using var json = JsonDocument.Parse(File.ReadAllText(ConfigPath));
        Assert.False(json.RootElement.TryGetProperty("PrivateKey", out _));
        Assert.True(json.RootElement.GetProperty("ProtectedPrivateKey").GetString()?.Length > 0);
    }

    public void Dispose()
    {
        if (Directory.Exists(_directory)) Directory.Delete(_directory, recursive: true);
    }
}
