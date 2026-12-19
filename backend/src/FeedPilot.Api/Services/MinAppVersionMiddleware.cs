using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.Caching.Memory;
using FeedPilot.Api.Data;

namespace FeedPilot.Api.Services;

/// <summary>
/// Blocks API requests from Android app builds below <c>MinAppVersion</c> (default 152),
/// while keeping version-check / versionsHtml and direct APK download endpoints accessible.
/// </summary>
public class MinAppVersionMiddleware
{
    private readonly RequestDelegate _next;
    private readonly int _minVersion;

    public MinAppVersionMiddleware(RequestDelegate next, IConfiguration config)
    {
        _next = next;
        _minVersion = config.GetValue<int?>("MinAppVersion")
            ?? config.GetValue<int?>("AppUpdate:MinAppVersion")
            ?? 152;
    }

    public async Task InvokeAsync(HttpContext context, AppDbContext db, IMemoryCache cache)
    {
        var path = context.Request.Path;
        if (!path.StartsWithSegments("/api") || IsExemptPath(path))
        {
            await _next(context);
            return;
        }

        // Only enforce against requests carrying an Android device header (or explicit version header).
        var versionCode = ResolveHeaderVersion(context.Request.Headers);
        var deviceId = context.Request.Headers["X-Device-Id"].ToString().Trim();

        if (!versionCode.HasValue && !string.IsNullOrWhiteSpace(deviceId))
        {
            var cacheKey = $"minver:dev:{deviceId}";
            if (!cache.TryGetValue<int?>(cacheKey, out versionCode))
            {
                var bridgeVer = await db.FeedBridgeDeviceStates.AsNoTracking()
                    .Where(d => d.DeviceId == deviceId && d.AppVersion != null)
                    .OrderByDescending(d => d.LastSeenAt)
                    .Select(d => d.AppVersion)
                    .FirstOrDefaultAsync(context.RequestAborted);

                var devVer = bridgeVer ?? await db.Devices.AsNoTracking()
                    .Where(d => d.DeviceId == deviceId && d.AppVersion != null)
                    .OrderByDescending(d => d.LastSeenAt)
                    .Select(d => d.AppVersion)
                    .FirstOrDefaultAsync(context.RequestAborted);

                versionCode = ParseAppVersionCode(devVer);
                cache.Set(cacheKey, versionCode, TimeSpan.FromSeconds(15));
            }
        }

        if (versionCode.HasValue && versionCode.Value < _minVersion)
        {
            context.Response.StatusCode = StatusCodes.Status426UpgradeRequired;
            await context.Response.WriteAsJsonAsync(new
            {
                error = $"App version {versionCode.Value} is blocked. Please update to version {_minVersion} or newer.",
                minVersion = _minVersion,
                currentVersion = versionCode.Value,
                versionsUrl = "/versionsHtml",
                downloadUrl = "/api/apk/latest"
            }, context.RequestAborted);
            return;
        }

        await _next(context);
    }

    private static bool IsExemptPath(PathString path) =>
        path.StartsWithSegments("/api/admin") ||
        path.StartsWithSegments("/api/version") ||
        path.StartsWithSegments("/api/versions") ||
        path.StartsWithSegments("/api/versionsHtml") ||
        path.StartsWithSegments("/api/apk");

    private static int? ResolveHeaderVersion(IHeaderDictionary headers)
    {
        if (int.TryParse(headers["X-App-Version-Code"].ToString().Trim(), out var explicitCode) && explicitCode > 0)
            return explicitCode;

        return ParseAppVersionCode(headers["X-App-Version"].ToString());
    }

    public static int? ParseAppVersionCode(string? version)
    {
        if (string.IsNullOrWhiteSpace(version)) return null;
        var trimmed = version.Trim().TrimStart('v', 'V');
        var plusIdx = trimmed.IndexOf('+');
        if (plusIdx > 0) trimmed = trimmed[..plusIdx];
        var dashIdx = trimmed.IndexOf('-');
        if (dashIdx > 0) trimmed = trimmed[..dashIdx];
        var parts = trimmed.Split('.', StringSplitOptions.RemoveEmptyEntries);
        if (parts.Length == 0) return null;
        return int.TryParse(parts[^1], out var code) ? code : null;
    }
}

public static class MinAppVersionMiddlewareExtensions
{
    public static IApplicationBuilder UseMinAppVersionGuard(this IApplicationBuilder app) =>
        app.UseMiddleware<MinAppVersionMiddleware>();
}
