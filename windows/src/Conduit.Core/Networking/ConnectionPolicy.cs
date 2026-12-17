namespace Conduit.Core.Networking;

internal static class ConnectionPolicy
{
    internal const int PendingLimit = 16;
    internal const int HeartbeatIntervalMs = 15_000;
    internal const int HeartbeatTimeoutMs = 10_000;
    internal const int EndpointLifetimeMs = 90_000;
    internal const int UnauthenticatedLifetimeMs = 120_000;
    internal const string SelectionPacket = "session-select";

    // Only the lower ordinal ID selects a socket or initiates automatic connections.
    internal static bool IsSelector(string localId, string remoteId) =>
        string.CompareOrdinal(localId, remoteId) < 0;

    internal static bool CanRetry(bool running, bool paired, bool held, bool occupied, long endpointAgeMs) =>
        running && paired && !held && !occupied && endpointAgeMs < EndpointLifetimeMs;

    internal static int RetryDelayMs(int failures, double jitter) =>
        (int)(Math.Min(25_000, 1_000 << Math.Min(failures, 5)) * (0.8 + 0.4 * jitter));
}

// One outstanding request per socket. A duplicated or late response cannot satisfy the next request.
internal sealed class HeartbeatProbe(string id, long startedAt, bool legacy)
{
    internal long? RoundTripMs(string? replyTo, long now)
    {
        long elapsed = now - startedAt;
        return elapsed < ConnectionPolicy.HeartbeatTimeoutMs &&
            (replyTo == id || (legacy && replyTo is null)) ? elapsed : null;
    }
}
