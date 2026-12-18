using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using Microsoft.AspNetCore.Authorization;
using Microsoft.AspNetCore.Mvc;
using Microsoft.AspNetCore.SignalR;
using Microsoft.EntityFrameworkCore;
using FeedPilot.Api.Data;
using FeedPilot.Api.Domain;
using FeedPilot.Api.Dtos;
using FeedPilot.Api.Hubs;
using FeedPilot.Api.Services;

namespace FeedPilot.Api.Controllers;

[ApiController]
[Route("api/devices")]
public class DevicesController : ControllerBase
{
    private readonly AppDbContext _db;
    private readonly IHubContext<ScreenCastHub, IScreenCastClient>? _screenCastHub;
    private readonly IWebHostEnvironment? _env;
    private readonly IConfiguration? _config;

    private const string WatchCookieName = "fp_watch_auth";
    private static readonly byte[] FallbackWatchSigningKey = RandomNumberGenerator.GetBytes(32);

    public DevicesController(
        AppDbContext db,
        IHubContext<ScreenCastHub, IScreenCastClient>? screenCastHub = null,
        IWebHostEnvironment? env = null,
        IConfiguration? config = null)
    {
        _db = db;
        _screenCastHub = screenCastHub;
        _env = env;
        _config = config;
    }

    /// <summary>
    /// Registers (or updates) a device/installation. Supports multi-instance installs:
    /// each cloned install carries a unique InstallationId + AppInstanceId.
    /// Also records active logged-in accounts on the device for live dashboard rendering.
    /// </summary>
    [AllowAnonymous]
    [HttpPost("register")]
    public async Task<ActionResult<DeviceDto>> Register(RegisterDeviceRequest req, CancellationToken ct)
    {
        var identity = this.ClientIdentity();
        var appId = identity.AppId;
        var deviceId = string.IsNullOrWhiteSpace(req.DeviceId) ? identity.DeviceId : req.DeviceId.Trim();
        var installationId = string.IsNullOrWhiteSpace(req.InstallationId) ? deviceId : req.InstallationId.Trim();

        var userId = User.Identity?.IsAuthenticated == true ? User.GetUserId() : (Guid?)null;
        var device = await FindDeviceAsync(appId, deviceId, installationId, req.AppInstanceId, userId, ct);
        if (device is null)
        {
            device = new Device { InstallationId = installationId };
            _db.Devices.Add(device);
        }
        else
        {
            await MergeDuplicateDeviceRowsAsync(device, appId, deviceId, ct);
        }

        device.AppId = appId;
        device.DeviceId = deviceId;
        device.InstallationId = installationId;
        device.AppInstanceId = req.AppInstanceId;
        device.AndroidId = req.AndroidId;
        device.AndroidVersion = req.AndroidVersion;
        device.AppVersion = req.AppVersion;
        device.DeviceModel = req.DeviceModel;
        if (!string.IsNullOrWhiteSpace(req.ActiveAccount)) device.ActiveAccount = req.ActiveAccount;
        if (req.LoggedInAccounts is not null)
            device.LoggedInAccountsJson = JsonSerializer.Serialize(req.LoggedInAccounts);

        device.LastSeenAt = DateTime.UtcNow;
        if (userId.HasValue)
            device.UserId = userId.Value;

        await _db.SaveChangesAsync(ct);

        var loggedInList = parseLoggedInAccounts(device.LoggedInAccountsJson);
        return Ok(new DeviceDto(device.Id, device.AppId, device.DeviceId, device.InstallationId,
            device.AppInstanceId, device.ActiveAccount, loggedInList, device.RegisteredAt));
    }

    /// <summary>
    /// Called by the app when opened or when accounts change to sync live logged-in account status to the dashboard.
    /// </summary>
    [AllowAnonymous]
    [HttpPost("sync-accounts")]
    public async Task<ActionResult<DeviceDto>> SyncAccounts(SyncDeviceAccountsRequest req, CancellationToken ct)
    {
        var identity = this.ClientIdentity();
        var appId = identity.AppId;
        var deviceId = string.IsNullOrWhiteSpace(req.DeviceId) ? identity.DeviceId : req.DeviceId.Trim();
        var installationId = string.IsNullOrWhiteSpace(req.InstallationId) ? deviceId : req.InstallationId.Trim();

        var userId = User.Identity?.IsAuthenticated == true ? User.GetUserId() : (Guid?)null;
        var device = await FindDeviceAsync(appId, deviceId, installationId, req.AppInstanceId, userId, ct);
        if (device is null)
        {
            device = new Device
            {
                AppId = appId,
                DeviceId = deviceId,
                InstallationId = installationId
            };
            _db.Devices.Add(device);
        }
        else
        {
            await MergeDuplicateDeviceRowsAsync(device, appId, deviceId, ct);
            device.AppId = appId;
            device.DeviceId = deviceId;
            device.InstallationId = installationId;
        }

        if (!string.IsNullOrWhiteSpace(req.ActiveAccount)) device.ActiveAccount = req.ActiveAccount;
        if (req.LoggedInAccounts is not null)
            device.LoggedInAccountsJson = JsonSerializer.Serialize(req.LoggedInAccounts);
        device.AppInstanceId = req.AppInstanceId;

        device.LastSeenAt = DateTime.UtcNow;
        if (userId.HasValue)
            device.UserId = userId.Value;

        await _db.SaveChangesAsync(ct);

        var loggedInList = parseLoggedInAccounts(device.LoggedInAccountsJson);
        return Ok(new DeviceDto(device.Id, device.AppId, device.DeviceId, device.InstallationId,
            device.AppInstanceId, device.ActiveAccount, loggedInList, device.RegisteredAt));
    }

    /// <summary>
    /// Returns a paginated list of all registered devices with their online/offline status and bridge on/off state.
    /// Supports text search filtering by model, device id, installation id, or accounts.
    /// </summary>
    [AllowAnonymous]
    [HttpGet]
    public async Task<ActionResult<PagedResult<DeviceListItemDto>>> List(
        [FromQuery] string? search,
        [FromQuery] int page = 1,
        [FromQuery] int pageSize = 20,
        CancellationToken ct = default)
    {
        page = Math.Max(1, page);
        pageSize = Math.Clamp(pageSize, 1, 100);

        try
        {
            var query = _db.Devices.AsNoTracking().AsQueryable();

            if (!string.IsNullOrWhiteSpace(search))
            {
                var term = search.Trim();
                query = query.Where(d =>
                    (d.DeviceModel != null && d.DeviceModel.Contains(term)) ||
                    (d.DeviceId != null && d.DeviceId.Contains(term)) ||
                    (d.InstallationId != null && d.InstallationId.Contains(term)) ||
                    (d.ActiveAccount != null && d.ActiveAccount.Contains(term)) ||
                    (d.LoggedInAccountsJson != null && d.LoggedInAccountsJson.Contains(term)) ||
                    (d.AndroidId != null && d.AndroidId.Contains(term)) ||
                    (d.AppId != null && d.AppId.Contains(term)));
            }

            var allDevices = await query.ToListAsync(ct);
            var groups = BuildDeviceGroups(allDevices)
                .OrderByDescending(g => g.LastSeenAt)
                .ToList();
            var total = groups.Count;

            var paged = groups
                .Skip((page - 1) * pageSize)
                .Take(pageSize)
                .ToList();

            var deviceIds = paged.Select(d => d.DeviceId).Where(id => !string.IsNullOrWhiteSpace(id)).Distinct().ToList();
            var bridgeStates = deviceIds.Count > 0
                ? await _db.FeedBridgeDeviceStates.AsNoTracking()
                    .Where(b => deviceIds.Contains(b.DeviceId))
                    .ToListAsync(ct)
                : new List<FeedBridgeDeviceState>();

            var bridgeMap = bridgeStates
                .GroupBy(b => b.DeviceId)
                .ToDictionary(
                    g => g.Key,
                    g => g.OrderByDescending(b => b.LastSeenAt).First()
                );

            var accountStates = deviceIds.Count > 0
                ? await _db.FeedBridgeAccountStates.AsNoTracking()
                    .Where(a => deviceIds.Contains(a.DeviceId))
                    .ToListAsync(ct)
                : new List<FeedBridgeAccountState>();

            var accountStateMap = accountStates
                .GroupBy(a => a.DeviceId)
                .ToDictionary(
                    g => g.Key,
                    g => g.GroupBy(a => (a.InstagramUsername ?? string.Empty).Trim().TrimStart('@'), StringComparer.OrdinalIgnoreCase)
                          .Where(ug => !string.IsNullOrWhiteSpace(ug.Key))
                          .Select(ug => ug.OrderByDescending(a => a.UpdatedAt).First())
                          .ToList()
                );

            var cloneCounts = groups
                .Where(g => !string.IsNullOrWhiteSpace(g.InstallationId))
                .GroupBy(g => g.InstallationId)
                .ToDictionary(g => g.Key, g => g.Count());

            var now = DateTime.UtcNow;
            var onlineThreshold = TimeSpan.FromMinutes(2);

            var items = paged.Select(d =>
            {
                bridgeMap.TryGetValue(d.DeviceId, out var bridge);

                var effectiveLastSeen = bridge is not null && bridge.LastSeenAt > d.LastSeenAt
                    ? bridge.LastSeenAt
                    : d.LastSeenAt;

                var isBridgeEnabled = bridge?.BridgeEnabled ?? false;
                var effectiveThreshold = isBridgeEnabled ? TimeSpan.FromSeconds(30) : onlineThreshold;
                var isOnline = (now - effectiveLastSeen) <= effectiveThreshold;
                var loggedInList = parseLoggedInAccounts(d.LoggedInAccountsJson);
                var cloneCount = !string.IsNullOrWhiteSpace(d.InstallationId) &&
                    cloneCounts.TryGetValue(d.InstallationId, out var count) ? count : 1;

                var activeAccountName = (d.ActiveAccount ?? bridge?.ActiveAccountUsername)?.Trim().TrimStart('@');
                var accountsList = new List<DeviceAccountStatusDto>();
                var seenUsers = new HashSet<string>(StringComparer.OrdinalIgnoreCase);

                if (accountStateMap.TryGetValue(d.DeviceId, out var deviceAccStates))
                {
                    foreach (var st in deviceAccStates.OrderByDescending(a =>
                        !string.IsNullOrWhiteSpace(activeAccountName) &&
                        string.Equals(a.InstagramUsername?.Trim().TrimStart('@'), activeAccountName, StringComparison.OrdinalIgnoreCase))
                        .ThenBy(a => a.InstagramUsername))
                    {
                        var uname = (st.InstagramUsername ?? string.Empty).Trim().TrimStart('@');
                        if (string.IsNullOrWhiteSpace(uname) || !seenUsers.Add(uname)) continue;
                        var isAct = !string.IsNullOrWhiteSpace(activeAccountName) &&
                            string.Equals(uname, activeAccountName, StringComparison.OrdinalIgnoreCase);
                        accountsList.Add(new DeviceAccountStatusDto(uname, st.Status.ToString(), isAct));
                    }
                }

                if (loggedInList is not null)
                {
                    foreach (var raw in loggedInList)
                    {
                        var uname = (raw ?? string.Empty).Trim().TrimStart('@');
                        if (string.IsNullOrWhiteSpace(uname) || !seenUsers.Add(uname)) continue;
                        var isAct = !string.IsNullOrWhiteSpace(activeAccountName) &&
                            string.Equals(uname, activeAccountName, StringComparison.OrdinalIgnoreCase);
                        accountsList.Add(new DeviceAccountStatusDto(uname, "Active", isAct));
                    }
                }

                if (!string.IsNullOrWhiteSpace(activeAccountName) && seenUsers.Add(activeAccountName))
                {
                    accountsList.Insert(0, new DeviceAccountStatusDto(activeAccountName, "Active", true));
                }

                return new DeviceListItemDto(
                    d.Id,
                    d.AppId,
                    d.DeviceId,
                    d.InstallationId,
                    d.AppInstanceId,
                    d.DeviceModel ?? bridge?.DeviceModel,
                    d.AndroidVersion ?? bridge?.AndroidVersion,
                    d.AppVersion ?? bridge?.AppVersion,
                    d.ActiveAccount ?? bridge?.ActiveAccountUsername,
                    loggedInList,
                    d.RegisteredAt,
                    effectiveLastSeen,
                    isOnline,
                    isBridgeEnabled,
                    bridge?.BatteryLevel,
                    bridge?.NetworkType,
                    cloneCount,
                    accountsList,
                    bridge?.ScreenCastEnabled ?? true,
                    ScreenCastHub.HasRecentScreenshot(d.DeviceId, TimeSpan.FromMinutes(2)),
                    Math.Max(1, bridge?.ScreenCastIntervalSeconds ?? 60),
                    bridge?.AccessibilityEnabled
                );
            }).ToList();

            return Ok(new PagedResult<DeviceListItemDto>(items, total, page, pageSize));
        }
        catch (Exception)
        {
            return Ok(new PagedResult<DeviceListItemDto>(new List<DeviceListItemDto>(), 0, page, pageSize));
        }
    }

    [AllowAnonymous]
    [HttpPost("{deviceId}/screen-cast")]
    public async Task<IActionResult> ToggleScreenCast(
        string deviceId,
        [FromBody] ToggleScreenCastRequest req,
        CancellationToken ct)
    {
        var cleanId = deviceId?.Trim();
        if (string.IsNullOrWhiteSpace(cleanId))
            return BadRequest(new { error = "deviceId is required." });

        var states = await _db.FeedBridgeDeviceStates
            .Where(d => d.DeviceId == cleanId)
            .ToListAsync(ct);

        var effectiveEnabled = true;
        var effectiveInterval = 60;
        foreach (var st in states)
        {
            if (req.Enabled.HasValue)
                st.ScreenCastEnabled = req.Enabled.Value;
            if (req.IntervalSeconds.HasValue)
                st.ScreenCastIntervalSeconds = Math.Max(1, req.IntervalSeconds.Value);
            st.UpdatedAt = DateTime.UtcNow;
            effectiveEnabled = st.ScreenCastEnabled;
            effectiveInterval = Math.Max(1, st.ScreenCastIntervalSeconds);
        }
        if (states.Count == 0)
        {
            if (req.Enabled.HasValue) effectiveEnabled = req.Enabled.Value;
            if (req.IntervalSeconds.HasValue) effectiveInterval = Math.Max(1, req.IntervalSeconds.Value);
        }
        if (states.Count > 0)
            await _db.SaveChangesAsync(ct);

        if (_screenCastHub is not null && req.Enabled.HasValue)
        {
            await _screenCastHub.Clients.Group($"device:{cleanId}").ScreenCastControl(req.Enabled.Value);
        }

        return Ok(new
        {
            success = true,
            deviceId = cleanId,
            screenCastEnabled = effectiveEnabled,
            screenCastIntervalSeconds = effectiveInterval,
            screenCastActive = ScreenCastHub.HasRecentScreenshot(cleanId, TimeSpan.FromMinutes(2))
        });
    }

    [AllowAnonymous]
    [HttpPost("{deviceId}/screenshot")]
    public async Task<IActionResult> UploadScreenshot(
        string deviceId,
        [FromBody] UploadScreenshotRequest req,
        CancellationToken ct)
    {
        var cleanId = deviceId?.Trim();
        if (string.IsNullOrWhiteSpace(cleanId) || string.IsNullOrWhiteSpace(req.FrameBase64))
            return BadRequest(new { error = "deviceId and frameBase64 are required." });

        byte[] bytes;
        try
        {
            bytes = Convert.FromBase64String(req.FrameBase64);
        }
        catch (FormatException)
        {
            return BadRequest(new { error = "Invalid base64 image payload." });
        }

        var id = Guid.NewGuid();
        var now = DateTime.UtcNow;
        var safeFolder = SanitizePathSegment(cleanId);
        var relUrl = $"/screenshots/{safeFolder}/{id:N}.jpg";
        var absPath = ResolveScreenshotDiskPath(relUrl);
        Directory.CreateDirectory(Path.GetDirectoryName(absPath)!);
        await System.IO.File.WriteAllBytesAsync(absPath, bytes, ct);

        _db.DeviceScreenshots.Add(new DeviceScreenshot
        {
            Id = id,
            DeviceId = cleanId,
            RelativeUrl = relUrl,
            Width = req.Width,
            Height = req.Height,
            SizeBytes = bytes.LongLength,
            CapturedAtUtc = now
        });
        await _db.SaveChangesAsync(ct);

        ScreenCastHub.SaveScreenshot(cleanId, req.FrameBase64, req.Width, req.Height);
        if (_screenCastHub is not null)
        {
            var ts = new DateTimeOffset(now).ToUnixTimeMilliseconds();
            await _screenCastHub.Clients.Group($"viewer:{cleanId}")
                .ScreenCastFrame(cleanId, req.FrameBase64, req.Width, req.Height, ts);
        }

        return Ok(new { success = true, id, url = relUrl, capturedAtUtc = now });
    }

    [AllowAnonymous]
    [HttpGet("{deviceId}/screenshot")]
    public async Task<IActionResult> GetLatestScreenshot(string deviceId, CancellationToken ct)
    {
        var cleanId = deviceId?.Trim();
        if (string.IsNullOrWhiteSpace(cleanId))
            return BadRequest(new { error = "deviceId is required." });

        var deviceState = await _db.FeedBridgeDeviceStates.AsNoTracking()
            .Where(d => d.DeviceId == cleanId)
            .OrderByDescending(d => d.LastSeenAt)
            .FirstOrDefaultAsync(ct);
        var screenCastEnabled = deviceState?.ScreenCastEnabled ?? true;
        var screenCastIntervalSeconds = Math.Max(1, deviceState?.ScreenCastIntervalSeconds ?? 60);

        var snap = ScreenCastHub.GetLatestScreenshot(cleanId);
        if (snap is not null)
        {
            return Ok(new
            {
                hasScreenshot = true,
                deviceId = snap.DeviceId,
                frameBase64 = snap.FrameBase64,
                width = snap.Width,
                height = snap.Height,
                capturedAtUtc = snap.CapturedAtUtc,
                screenCastEnabled,
                screenCastIntervalSeconds
            });
        }

        var latest = await _db.DeviceScreenshots.AsNoTracking()
            .Where(s => s.DeviceId == cleanId)
            .OrderByDescending(s => s.CapturedAtUtc)
            .FirstOrDefaultAsync(ct);
        if (latest is null)
            return Ok(new { hasScreenshot = false, screenCastEnabled, screenCastIntervalSeconds });

        return Ok(new
        {
            hasScreenshot = true,
            deviceId = latest.DeviceId,
            url = latest.RelativeUrl,
            width = latest.Width,
            height = latest.Height,
            capturedAtUtc = latest.CapturedAtUtc,
            screenCastEnabled,
            screenCastIntervalSeconds
        });
    }

    [AllowAnonymous]
    [HttpGet("{deviceId}/screenshots")]
    public async Task<IActionResult> ListScreenshots(
        string deviceId,
        [FromQuery] string? filter = "all",
        [FromQuery] string? from = null,
        [FromQuery] string? to = null,
        [FromQuery] int? tzOffsetMinutes = null,
        [FromQuery] int page = 1,
        [FromQuery] int pageSize = 24,
        CancellationToken ct = default)
    {
        var cleanId = deviceId?.Trim();
        if (string.IsNullOrWhiteSpace(cleanId))
            return BadRequest(new { error = "deviceId is required." });

        page = Math.Max(1, page);
        pageSize = Math.Clamp(pageSize, 1, 100);

        var (startUtc, endUtc) = ResolveDateWindow(filter, from, to, tzOffsetMinutes);
        var query = _db.DeviceScreenshots.AsNoTracking()
            .Where(s => s.DeviceId == cleanId);

        if (startUtc.HasValue) query = query.Where(s => s.CapturedAtUtc >= startUtc.Value);
        if (endUtc.HasValue) query = query.Where(s => s.CapturedAtUtc < endUtc.Value);

        var total = await query.CountAsync(ct);
        var totalPages = Math.Max(1, (total + pageSize - 1) / pageSize);
        page = Math.Min(page, totalPages);

        var items = await query
            .OrderByDescending(s => s.CapturedAtUtc)
            .Skip((page - 1) * pageSize)
            .Take(pageSize)
            .Select(s => new DeviceScreenshotItemDto(
                s.Id,
                s.DeviceId,
                s.RelativeUrl,
                s.Width,
                s.Height,
                s.SizeBytes,
                s.CapturedAtUtc))
            .ToListAsync(ct);

        return Ok(new { items, total, page, pageSize, totalPages });
    }

    [AllowAnonymous]
    [HttpPost("{deviceId}/screenshots/bulk-delete")]
    public async Task<IActionResult> BulkDeleteScreenshots(
        string deviceId,
        [FromBody] BulkDeleteScreenshotsRequest req,
        CancellationToken ct)
    {
        var cleanId = deviceId?.Trim();
        if (string.IsNullOrWhiteSpace(cleanId))
            return BadRequest(new { error = "deviceId is required." });

        IQueryable<DeviceScreenshot> query = _db.DeviceScreenshots
            .Where(s => s.DeviceId == cleanId);

        if (req.Ids is { Count: > 0 })
        {
            query = query.Where(s => req.Ids.Contains(s.Id));
        }
        else
        {
            var (startUtc, endUtc) = ResolveDateWindow(req.Filter, req.From, req.To, req.TzOffsetMinutes);
            if (startUtc.HasValue) query = query.Where(s => s.CapturedAtUtc >= startUtc.Value);
            if (endUtc.HasValue) query = query.Where(s => s.CapturedAtUtc < endUtc.Value);
        }

        var toDelete = await query.ToListAsync(ct);
        foreach (var item in toDelete)
        {
            var absPath = ResolveScreenshotDiskPath(item.RelativeUrl);
            try
            {
                if (System.IO.File.Exists(absPath))
                    System.IO.File.Delete(absPath);
            }
            catch { }
        }

        if (toDelete.Count > 0)
        {
            _db.DeviceScreenshots.RemoveRange(toDelete);
            await _db.SaveChangesAsync(ct);
        }

        return Ok(new { success = true, deletedCount = toDelete.Count });
    }

    private string ResolveScreenshotDiskPath(string relativeUrl)
    {
        var webRoot = _env?.WebRootPath;
        if (string.IsNullOrWhiteSpace(webRoot))
        {
            var contentRoot = _env?.ContentRootPath ?? AppContext.BaseDirectory;
            webRoot = Path.Combine(contentRoot, "wwwroot");
        }
        var trimmed = relativeUrl.TrimStart('/').Replace('/', Path.DirectorySeparatorChar);
        return Path.Combine(webRoot, trimmed);
    }

    private static string SanitizePathSegment(string input)
    {
        var chars = input.Select(c => char.IsLetterOrDigit(c) || c == '-' || c == '_' ? c : '_').ToArray();
        var s = new string(chars).Trim('_');
        return string.IsNullOrWhiteSpace(s) ? "device" : s;
    }

    private static (DateTime? StartUtc, DateTime? EndUtc) ResolveDateWindow(
        string? filter,
        string? from,
        string? to,
        int? tzOffsetMinutes)
    {
        // JS getTimezoneOffset() returns (UTC - local) in minutes, e.g. -330 for IST (+05:30).
        var localOffset = TimeSpan.FromMinutes(-(tzOffsetMinutes ?? 0));
        var nowLocal = DateTime.UtcNow + localOffset;
        var todayLocal = nowLocal.Date;

        var norm = (filter ?? "all").Trim().ToLowerInvariant();
        if (norm == "today")
        {
            var startUtc = DateTime.SpecifyKind(todayLocal - localOffset, DateTimeKind.Utc);
            return (startUtc, startUtc.AddDays(1));
        }
        if (norm == "yesterday")
        {
            var yestLocal = todayLocal.AddDays(-1);
            var startUtc = DateTime.SpecifyKind(yestLocal - localOffset, DateTimeKind.Utc);
            return (startUtc, startUtc.AddDays(1));
        }
        if (norm == "range" || !string.IsNullOrWhiteSpace(from) || !string.IsNullOrWhiteSpace(to))
        {
            DateTime? start = DateTime.TryParse(from, out var f) ? f.Date : null;
            DateTime? end = DateTime.TryParse(to, out var t) ? t.Date : null;
            if (start.HasValue && end.HasValue && start.Value > end.Value)
                (start, end) = (end, start);

            var startUtc = start.HasValue ? DateTime.SpecifyKind(start.Value - localOffset, DateTimeKind.Utc) : (DateTime?)null;
            var endUtc = end.HasValue ? DateTime.SpecifyKind(end.Value.AddDays(1) - localOffset, DateTimeKind.Utc) : (DateTime?)null;
            return (startUtc, endUtc);
        }
        return (null, null);
    }

    private static IEnumerable<Device> BuildDeviceGroups(IEnumerable<Device> devices) =>
        devices
            .GroupBy(DeviceGroupKey)
            .Select(group =>
            {
                var ordered = group
                    .OrderByDescending(d => d.LastSeenAt)
                    .ThenByDescending(d => d.RegisteredAt)
                    .ToList();
                var canonical = ordered.First();
                var loggedInAccounts = ordered
                    .SelectMany(d => parseLoggedInAccounts(d.LoggedInAccountsJson) ?? new List<string>())
                    .Where(a => !string.IsNullOrWhiteSpace(a))
                    .Distinct(StringComparer.OrdinalIgnoreCase)
                    .ToList();
                canonical.LoggedInAccountsJson = loggedInAccounts.Count > 0
                    ? JsonSerializer.Serialize(loggedInAccounts)
                    : ordered.FirstOrDefault(d => !string.IsNullOrWhiteSpace(d.LoggedInAccountsJson))?.LoggedInAccountsJson;
                canonical.ActiveAccount ??= ordered.FirstOrDefault(d => !string.IsNullOrWhiteSpace(d.ActiveAccount))?.ActiveAccount;
                canonical.UserId ??= ordered.FirstOrDefault(d => d.UserId.HasValue)?.UserId;
                canonical.DeviceModel ??= ordered.FirstOrDefault(d => !string.IsNullOrWhiteSpace(d.DeviceModel))?.DeviceModel;
                canonical.AppVersion ??= ordered.FirstOrDefault(d => !string.IsNullOrWhiteSpace(d.AppVersion))?.AppVersion;
                canonical.AndroidVersion ??= ordered.FirstOrDefault(d => !string.IsNullOrWhiteSpace(d.AndroidVersion))?.AndroidVersion;
                canonical.AndroidId ??= ordered.FirstOrDefault(d => !string.IsNullOrWhiteSpace(d.AndroidId))?.AndroidId;
                canonical.AppInstanceId ??= ordered.FirstOrDefault(d => !string.IsNullOrWhiteSpace(d.AppInstanceId))?.AppInstanceId;
                canonical.RegisteredAt = ordered.Min(d => d.RegisteredAt);
                canonical.LastSeenAt = ordered.Max(d => d.LastSeenAt);
                return canonical;
            });

    private static string DeviceGroupKey(Device device)
    {
        var appId = string.IsNullOrWhiteSpace(device.AppId)
            ? ClientIdentityDefaults.Unknown
            : device.AppId.Trim().ToLowerInvariant();
        var appInstanceId = device.AppInstanceId?.Trim().ToLowerInvariant();
        if (!string.IsNullOrWhiteSpace(appInstanceId)) return $"{appId}|instance|{appInstanceId}";

        var deviceId = device.DeviceId?.Trim().ToLowerInvariant();
        if (!string.IsNullOrWhiteSpace(deviceId)) return $"{appId}|device|{deviceId}";

        var installationId = device.InstallationId?.Trim().ToLowerInvariant() ?? string.Empty;
        return $"{appId}|install|{installationId}";
    }

    private static List<string>? parseLoggedInAccounts(string? json)
    {
        if (string.IsNullOrWhiteSpace(json)) return null;
        try { return JsonSerializer.Deserialize<List<string>>(json); }
        catch { return null; }
    }

    private async Task<Device?> FindDeviceAsync(
        string appId,
        string deviceId,
        string installationId,
        string? appInstanceId,
        Guid? userId,
        CancellationToken ct)
    {
        var instance = appInstanceId?.Trim();
        if (!string.IsNullOrWhiteSpace(instance))
        {
            var exact = await _db.Devices.FirstOrDefaultAsync(d =>
                d.AppId == appId &&
                d.DeviceId == deviceId &&
                d.AppInstanceId == instance, ct);
            if (exact is not null) return exact;
        }

        if (string.IsNullOrWhiteSpace(instance))
        {
            var legacy = await _db.Devices.FirstOrDefaultAsync(d =>
                d.AppId == appId &&
                d.DeviceId == deviceId, ct);
            if (legacy is not null) return legacy;
        }

        return await _db.Devices.FirstOrDefaultAsync(d =>
            d.AppId == ClientIdentityDefaults.Unknown &&
            d.DeviceId == deviceId, ct);
    }

    private async Task MergeDuplicateDeviceRowsAsync(Device canonical, string appId, string deviceId, CancellationToken ct)
    {
        var duplicates = await _db.Devices
            .Where(d => d.Id != canonical.Id &&
                        d.DeviceId == deviceId &&
                        (d.AppId == appId || d.AppId == ClientIdentityDefaults.Unknown))
            .ToListAsync(ct);

        var canonicalInstance = canonical.AppInstanceId?.Trim();
        var mergeable = duplicates
            .Where(d => ShouldMergeDeviceRows(canonicalInstance, d.AppInstanceId))
            .ToList();

        foreach (var duplicate in mergeable)
        {
            canonical.UserId ??= duplicate.UserId;
            canonical.ActiveAccount ??= duplicate.ActiveAccount;
            canonical.LoggedInAccountsJson ??= duplicate.LoggedInAccountsJson;
            canonical.RegisteredAt = canonical.RegisteredAt <= duplicate.RegisteredAt
                ? canonical.RegisteredAt
                : duplicate.RegisteredAt;
            if (duplicate.LastSeenAt > canonical.LastSeenAt) canonical.LastSeenAt = duplicate.LastSeenAt;
        }

        if (mergeable.Count > 0)
        {
            _db.Devices.RemoveRange(mergeable);
        }
    }

    private static bool ShouldMergeDeviceRows(string? canonicalInstance, string? duplicateInstance)
    {
        var otherInstance = duplicateInstance?.Trim();
        if (string.IsNullOrWhiteSpace(canonicalInstance))
            return string.IsNullOrWhiteSpace(otherInstance);

        return string.IsNullOrWhiteSpace(otherInstance) ||
               string.Equals(canonicalInstance, otherInstance, StringComparison.Ordinal);
    }

    [AllowAnonymous]
    [HttpGet("watch/status")]
    public IActionResult GetWatchStatus()
    {
        return Ok(new { unlocked = HasValidWatchCookie() });
    }

    [AllowAnonymous]
    [HttpPost("watch/verify")]
    public IActionResult VerifyWatchPasscode([FromBody] WatchVerifyRequest? req)
    {
        var passcode = req?.Passcode ?? string.Empty;
        if (string.IsNullOrEmpty(passcode))
            return Unauthorized(new { ok = false, error = "Please enter the passcode." });

        var expectedHex = (_config?["Watch:PasscodeHash"]
            ?? _config?["WATCH_PASSCODE_HASH"])?.Trim().ToLowerInvariant();

        if (string.IsNullOrWhiteSpace(expectedHex))
            return StatusCode(StatusCodes.Status503ServiceUnavailable,
                new { ok = false, error = "Watch passcode is not configured on the server." });

        byte[] expectedBytes;
        try
        {
            expectedBytes = Convert.FromHexString(expectedHex);
        }
        catch (FormatException)
        {
            return StatusCode(StatusCodes.Status500InternalServerError,
                new { ok = false, error = "Invalid WATCH_PASSCODE_HASH configuration on the server." });
        }

        var actualBytes = SHA256.HashData(Encoding.UTF8.GetBytes(passcode));
        if (actualBytes.Length != expectedBytes.Length ||
            !CryptographicOperations.FixedTimeEquals(actualBytes, expectedBytes))
        {
            return Unauthorized(new { ok = false, error = "Incorrect passcode." });
        }

        var expiresAt = DateTimeOffset.UtcNow.AddHours(12);
        var token = CreateWatchCookieToken(expiresAt.ToUnixTimeSeconds());
        Response.Cookies.Append(WatchCookieName, token, new CookieOptions
        {
            HttpOnly = true,
            IsEssential = true,
            SameSite = SameSiteMode.Lax,
            Secure = Request.IsHttps,
            Expires = expiresAt,
            Path = "/"
        });

        return Ok(new { ok = true });
    }

    private byte[] GetWatchSigningKey()
    {
        var secret = _config?["Jwt:Secret"] ?? _config?["Admin:ApiKey"];
        if (!string.IsNullOrWhiteSpace(secret))
            return SHA256.HashData(Encoding.UTF8.GetBytes("feedpilot-watch:" + secret));
        return FallbackWatchSigningKey;
    }

    private string CreateWatchCookieToken(long expiresUnixSeconds)
    {
        var payload = expiresUnixSeconds.ToString();
        using var hmac = new HMACSHA256(GetWatchSigningKey());
        var sig = hmac.ComputeHash(Encoding.UTF8.GetBytes(payload));
        return $"{payload}.{Convert.ToHexString(sig).ToLowerInvariant()}";
    }

    private bool HasValidWatchCookie()
    {
        if (!Request.Cookies.TryGetValue(WatchCookieName, out var token) || string.IsNullOrWhiteSpace(token))
            return false;

        var parts = token.Split('.');
        if (parts.Length != 2 || !long.TryParse(parts[0], out var expUnix))
            return false;

        if (DateTimeOffset.UtcNow.ToUnixTimeSeconds() > expUnix)
            return false;

        byte[] providedSig;
        try
        {
            providedSig = Convert.FromHexString(parts[1]);
        }
        catch (FormatException)
        {
            return false;
        }

        using var hmac = new HMACSHA256(GetWatchSigningKey());
        var expectedSig = hmac.ComputeHash(Encoding.UTF8.GetBytes(parts[0]));
        return providedSig.Length == expectedSig.Length &&
               CryptographicOperations.FixedTimeEquals(providedSig, expectedSig);
    }
}
