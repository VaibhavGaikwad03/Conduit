using System.Text.Json.Nodes;
using Conduit.Core.Protocol;

namespace Conduit.Core.Networking;

internal enum PacketPriority { Critical, Interactive, Normal, Bulk }

internal static class PacketScheduling
{
    internal const int MaxOutgoingFrame = 1024 * 1024;
    internal const int HandshakeFrameLimit = 64 * 1024;

    internal static PacketPriority Priority(string type, int bytes) => type switch
    {
        PacketType.Ping or PacketType.Pong or PacketType.Disconnect or PacketType.Unpair or
        PacketType.PairRequest or PacketType.PairCommit or PacketType.PairNonce or PacketType.PairResponse or
        PacketType.PairFinalize or PacketType.PairCancel or ConnectionPolicy.SelectionPacket => PacketPriority.Critical,
        PacketType.Input or PacketType.PcInput or PacketType.MediaCommand or PacketType.RemoteCommand or
        PacketType.NotificationAction or PacketType.SmsSend or PacketType.OpenLink or
        PacketType.WebcamStart or PacketType.WebcamStop or PacketType.WebcamSwitch or
        PacketType.ScreenStart or PacketType.ScreenStop or PacketType.DesktopStart or PacketType.DesktopStop or
        PacketType.FileSearch or PacketType.FileSearchCancel or PacketType.DirList or PacketType.FileRequest =>
            PacketPriority.Interactive,
        PacketType.FileOffer or PacketType.FileChunk or PacketType.FileComplete or PacketType.FileCancel or
        PacketType.FileSearchResult or PacketType.DirListResult or PacketType.SmsList => PacketPriority.Bulk,
        PacketType.Battery or PacketType.DeviceStatus or PacketType.MediaState or
        PacketType.Clipboard or PacketType.Notification or PacketType.FileAccept or PacketType.FileResult => PacketPriority.Normal,
        _ => bytes >= 32 * 1024 ? PacketPriority.Bulk : PacketPriority.Normal
    };

    internal static string? ReplaceableKey(Packet packet) => packet.Type switch
    {
        PacketType.Battery or PacketType.DeviceStatus or PacketType.MediaState => packet.Type,
        PacketType.PcInput when packet.Body["action"] is JsonValue action &&
            action.TryGetValue<string>(out var name) && name == "moveabs" => "moveabs",
        _ => null
    };
}
