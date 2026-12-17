using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Serialization;
using Conduit.Core.Logging;
using Conduit.Core.Models;
using Conduit.Core.Security;
using Serilog;

namespace Conduit.Core.Storage;

/// <summary>Persisted app settings + identity, saved to %LOCALAPPDATA%\Conduit\config.json.</summary>
public sealed class AppConfig
{
    [JsonRequired]
    public string DeviceId { get; set; } = Guid.NewGuid().ToString("N");
    public string DeviceName { get; set; } = Environment.MachineName;
    [JsonInclude]
    internal string? ProtectedPrivateKey { get; set; }
    public string LogLevel { get; set; } = "Information";
    public bool AutoAcceptFromPaired { get; set; } = true;
    public string DownloadFolder { get; set; } =
        Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), "Downloads", "Conduit");
    public List<PairedDevice> PairedDevices { get; set; } = [];
}

public sealed class IdentityStorageException : IOException
{
    internal IdentityStorageException() : base(
        "Conduit could not open or protect its device identity. Sign in with the original Windows account and retry. Keep the existing configuration for recovery.")
    {
    }
}

/// <summary>Loads and saves <see cref="AppConfig"/> and the trusted-device list.</summary>
public sealed class AppStore
{
    private static readonly ILogger Log = ConduitLog.For("Storage");
    private static readonly JsonSerializerOptions JsonOpts = new() { WriteIndented = true };
    private readonly object _lock = new();
    private readonly string _configPath;
    private CryptoService? _identity;

    public AppStore() : this(Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Conduit", "config.json"))
    {
    }

    internal AppStore(string configPath) => _configPath = configPath;

    public AppConfig Config { get; private set; } = new();
    internal CryptoService Identity => _identity ?? throw new IdentityStorageException();

    public AppStore Load()
    {
        lock (_lock)
        {
            if (_identity is not null) return this;
            try
            {
                using var configFile = OpenConfig();
                if (configFile is null)
                {
                    var config = new AppConfig();
                    var identity = new CryptoService();
                    ProtectAndSave(config, identity);
                    Config = config;
                    _identity = identity;
                    Log.Information("Created a protected device identity");
                    return this;
                }

                using var json = JsonDocument.Parse(configFile);
                configFile.Dispose(); // Release the destination before atomic replacement on Windows.
                var loaded = json.Deserialize<AppConfig>(JsonOpts) ?? throw new InvalidDataException();
                if (string.IsNullOrWhiteSpace(loaded.DeviceId) || loaded.PairedDevices is null)
                    throw new InvalidDataException();

                if (json.RootElement.TryGetProperty("ProtectedPrivateKey", out _))
                {
                    // A protected identity always takes precedence. A failure must stop startup.
                    byte[] key = Unprotect(loaded);
                    try
                    {
                        var identity = CryptoService.ImportIdentity(key);
                        if (json.RootElement.TryGetProperty("PrivateKey", out _))
                            SaveConfig(loaded);
                        _identity = identity;
                    }
                    finally
                    {
                        CryptographicOperations.ZeroMemory(key);
                    }
                }
                else
                {
                    if (!json.RootElement.TryGetProperty("PrivateKey", out var legacy) ||
                        legacy.GetString() is not { Length: > 0 } legacyKey)
                        throw new InvalidDataException();
                    byte[] key = Convert.FromBase64String(legacyKey);
                    try
                    {
                        var identity = CryptoService.ImportIdentity(key);
                        ProtectAndSave(loaded, identity);
                        _identity = identity;
                        Log.Information("Migrated the existing device identity to Windows DPAPI");
                    }
                    finally
                    {
                        CryptographicOperations.ZeroMemory(key);
                    }
                }

                Config = loaded;
                Log.Information("Loaded config; {Count} paired device(s)", Config.PairedDevices.Count);
            }
            catch (Exception ex)
            {
                // Parsing and provider exceptions may include data from the identity store.
                Log.Error("Device identity storage failed ({ErrorType})", ex.GetType().Name);
                throw new IdentityStorageException();
            }
            return this;
        }
    }

    private FileStream? OpenConfig()
    {
        try { return File.OpenRead(_configPath); }
        catch (FileNotFoundException) { return null; }
        catch (DirectoryNotFoundException) { return null; }
    }

    private void ProtectAndSave(AppConfig config, CryptoService identity)
    {
        if (!OperatingSystem.IsWindows()) throw new PlatformNotSupportedException();

        byte[] key = identity.ExportIdentity();
        try
        {
            config.ProtectedPrivateKey = Convert.ToBase64String(
                ProtectedData.Protect(key, IdentityEntropy(config), DataProtectionScope.CurrentUser));
            byte[] verified = Unprotect(config);
            try
            {
                if (!CryptographicOperations.FixedTimeEquals(key, verified))
                    throw new CryptographicException();
            }
            finally { CryptographicOperations.ZeroMemory(verified); }

            // The verified blob and removal of the legacy field are one disk update.
            SaveConfig(config);
        }
        finally { CryptographicOperations.ZeroMemory(key); }
    }

    private static byte[] Unprotect(AppConfig config)
    {
        if (!OperatingSystem.IsWindows()) throw new PlatformNotSupportedException();
        if (string.IsNullOrEmpty(config.ProtectedPrivateKey)) throw new InvalidDataException();
        return ProtectedData.Unprotect(Convert.FromBase64String(config.ProtectedPrivateKey),
            IdentityEntropy(config), DataProtectionScope.CurrentUser);
    }

    private static byte[] IdentityEntropy(AppConfig config) =>
        Encoding.UTF8.GetBytes("Conduit identity storage v1:" + config.DeviceId);

    private void SaveConfig(AppConfig config)
    {
        Directory.CreateDirectory(Path.GetDirectoryName(_configPath)!);
        string tempPath = _configPath + "." + Guid.NewGuid().ToString("N") + ".tmp";
        try
        {
            using (var stream = new FileStream(tempPath, FileMode.CreateNew, FileAccess.Write, FileShare.None))
            {
                JsonSerializer.Serialize(stream, config, JsonOpts);
                stream.Flush(flushToDisk: true);
            }
            File.Move(tempPath, _configPath, overwrite: true);
        }
        finally { File.Delete(tempPath); }
    }

    public void Save()
    {
        lock (_lock)
        {
            try
            {
                if (_identity is null) throw new IdentityStorageException();
                SaveConfig(Config);
            }
            catch (Exception ex)
            {
                Log.Error("Failed to save config ({ErrorType})", ex.GetType().Name);
            }
        }
    }

    public bool IsPaired(string deviceId) => GetPaired(deviceId) is not null;

    public PairedDevice? GetPaired(string deviceId)
    {
        lock (_lock) return Config.PairedDevices.FirstOrDefault(d => d.DeviceId == deviceId);
    }

    public bool TryAddPaired(PairedDevice device)
    {
        lock (_lock)
        {
            if (GetPaired(device.DeviceId) is { } existing)
                return existing.PublicKey == device.PublicKey;
            Config.PairedDevices.Add(device);
            Save();
        }
        Log.Information("Paired with {Name} ({Id})", device.Name, device.DeviceId);
        return true;
    }

    public void RemovePaired(string deviceId)
    {
        lock (_lock) Config.PairedDevices.RemoveAll(d => d.DeviceId == deviceId);
        Save();
        Log.Information("Unpaired {Id}", deviceId);
    }
}
