using System.Collections.Concurrent;
using Microsoft.AspNetCore.SignalR;

namespace FeedPilot.Api.Hubs;

public interface IScreenCastClient
{
    Task ScreenCastFrame(string deviceId, string frameBase64, int width, int height, long ts);
    Task ScreenCastControl(bool enabled);
    Task ViewerCountChanged(int count);
}

public record ScreenCastSnapshot(
    string DeviceId,
    string FrameBase64,
    int Width,
    int Height,
    DateTime CapturedAtUtc);

public class ScreenCastHub : Hub<IScreenCastClient>
{
    private static readonly ConcurrentDictionary<string, ScreenCastSnapshot> LatestScreenshots = new(StringComparer.OrdinalIgnoreCase);

    public static void SaveScreenshot(string deviceId, string frameBase64, int width, int height)
    {
        if (string.IsNullOrWhiteSpace(deviceId) || string.IsNullOrEmpty(frameBase64)) return;
        LatestScreenshots[deviceId.Trim()] = new ScreenCastSnapshot(
            deviceId.Trim(),
            frameBase64,
            width,
            height,
            DateTime.UtcNow
        );
    }

    public static ScreenCastSnapshot? GetLatestScreenshot(string deviceId)
    {
        if (string.IsNullOrWhiteSpace(deviceId)) return null;
        return LatestScreenshots.TryGetValue(deviceId.Trim(), out var snap) ? snap : null;
    }

    public static bool HasRecentScreenshot(string deviceId, TimeSpan window)
    {
        var snap = GetLatestScreenshot(deviceId);
        return snap is not null && (DateTime.UtcNow - snap.CapturedAtUtc) <= window;
    }

    public async Task JoinViewer(string deviceId)
    {
        var cleanId = deviceId?.Trim();
        if (string.IsNullOrWhiteSpace(cleanId)) return;
        await Groups.AddToGroupAsync(Context.ConnectionId, $"viewer:{cleanId}");
    }

    public async Task LeaveViewer(string deviceId)
    {
        var cleanId = deviceId?.Trim();
        if (string.IsNullOrWhiteSpace(cleanId)) return;
        await Groups.RemoveFromGroupAsync(Context.ConnectionId, $"viewer:{cleanId}");
    }
}
