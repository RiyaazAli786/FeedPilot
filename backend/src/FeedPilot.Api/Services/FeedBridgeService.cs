using System.Collections.Concurrent;
using System.Diagnostics;
using System.Text.Json;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.Caching.Memory;
using FeedPilot.Api.Data;
using FeedPilot.Api.Domain;
using FeedPilot.Api.Dtos;

namespace FeedPilot.Api.Services;

public interface IFeedBridgeService
{
    Task<BridgeFeedResponse> ExecuteFeedAsync(BridgeFeedRequest request, CancellationToken ct);
    Task<BridgeHeartbeatResponse> HeartbeatAsync(Guid? userId, string appId, BridgeHeartbeatRequest request, CancellationToken ct);
    Task<BridgeJobDto?> PollAsync(string appId, string deviceId, string installationId, CancellationToken ct);
    Task<BridgeJobDto?> PollAsync(string appId, string deviceId, string installationId, TimeSpan? waitTimeout, CancellationToken ct);
    Task<BridgeJobResultDto> CompleteAsync(Guid id, string appId, string deviceId, CompleteBridgeJobRequest request, CancellationToken ct);
    Task<BridgeJobResultDto> FailAsync(Guid id, string appId, string deviceId, FailBridgeJobRequest request, CancellationToken ct);
    Task SweepExpiredAsync(CancellationToken ct);
}

public class FeedBridgeService : IFeedBridgeService
{
    private static readonly SemaphoreSlim SelectionGate = new(1, 1);
    private static readonly JsonSerializerOptions JsonOptions = new(JsonSerializerDefaults.Web);
    private static readonly TimeSpan OnlineWindow = TimeSpan.FromSeconds(15);
    private static readonly TimeSpan JobTimeout = TimeSpan.FromSeconds(30);
    private static readonly TimeSpan AttemptTimeout = TimeSpan.FromSeconds(10);
    private static readonly TimeSpan PickupTimeout = TimeSpan.FromSeconds(8);
    private static readonly TimeSpan ResponseCacheTtl = TimeSpan.FromSeconds(90);

    private static readonly ConcurrentDictionary<string, Task<BridgeFeedResponse>> _inFlightRequests = new();
    private static readonly ConcurrentDictionary<string, TaskCompletionSource<bool>> _pollWaiters = new();
    private static readonly ConcurrentDictionary<Guid, TaskCompletionSource<bool>> _activeJobRunningSignals = new();
    private static readonly ConcurrentDictionary<Guid, TaskCompletionSource<bool>> _activeJobCompletions = new();

    private static string GetDeviceKey(string appId, string deviceId, string installationId) =>
        $"{appId}:{deviceId}:{installationId}";

    private static TaskCompletionSource<bool> RegisterDeviceWaiter(string appId, string deviceId, string installationId)
    {
        var key = GetDeviceKey(appId, deviceId, installationId);
        var tcs = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
        _pollWaiters[key] = tcs;
        return tcs;
    }

    private static void UnregisterDeviceWaiter(string appId, string deviceId, string installationId, TaskCompletionSource<bool> waiter)
    {
        var key = GetDeviceKey(appId, deviceId, installationId);
        if (_pollWaiters.TryGetValue(key, out var current) && ReferenceEquals(current, waiter))
        {
            _pollWaiters.TryRemove(key, out _);
        }
    }

    private static void SignalDevicePoll(string appId, string deviceId, string installationId)
    {
        var key = GetDeviceKey(appId, deviceId, installationId);
        if (_pollWaiters.TryRemove(key, out var tcs))
        {
            tcs.TrySetResult(true);
        }
    }

    private static void SignalJobRunning(Guid jobId)
    {
        if (_activeJobRunningSignals.TryGetValue(jobId, out var tcs))
        {
            tcs.TrySetResult(true);
        }
    }

    private static void SignalJobCompletion(Guid jobId)
    {
        if (_activeJobCompletions.TryGetValue(jobId, out var tcs))
        {
            tcs.TrySetResult(true);
        }
    }

    private readonly AppDbContext _db;
    private readonly ILogger<FeedBridgeService> _logger;
    private readonly IMemoryCache? _cache;

    public FeedBridgeService(AppDbContext db, ILogger<FeedBridgeService> logger, IMemoryCache? cache = null)
    {
        _db = db;
        _logger = logger;
        _cache = cache;
    }

    public async Task<BridgeFeedResponse> ExecuteFeedAsync(BridgeFeedRequest request, CancellationToken ct)
    {
        var username = NormalizeUsername(request.Username);
        var userId = request.UserId?.Trim();
        if (string.IsNullOrWhiteSpace(username) && !string.IsNullOrWhiteSpace(userId) && !userId.All(char.IsDigit))
        {
            username = NormalizeUsername(userId);
        }
        if (string.IsNullOrWhiteSpace(username) && string.IsNullOrWhiteSpace(userId))
            return Fail("INVALID_REQUEST", "Username or userId is required.");

        var normalizedLimit = Math.Clamp(request.Limit, 1, 50);
        var targetKey = !string.IsNullOrWhiteSpace(username) ? $"u:{username}" : $"id:{userId}";
        var responseCacheKey = $"bridge-feed-cache:{targetKey}:{normalizedLimit}:{request.MaxId?.Trim()}:{request.IncludeStories}";

        if (_cache is not null && _cache.TryGetValue(responseCacheKey, out BridgeFeedResponse? cachedResponse) && cachedResponse is not null)
        {
            _logger.LogInformation(
                "Bridge feed cache hit for target {TargetKey} (Code={Code}, OriginalJobId={JobId}, OriginalAccount=@{Account}).",
                targetKey, cachedResponse.Code ?? "OK", cachedResponse.JobId, cachedResponse.AccountUsername);
            return cachedResponse with { Source = "cache", DurationMs = 0 };
        }

        var dedupeKey = !string.IsNullOrWhiteSpace(request.RequestId)
            ? $"req:{request.RequestId.Trim()}"
            : $"target:{targetKey}:{normalizedLimit}:{request.MaxId?.Trim()}:{request.IncludeStories}";

        Task<BridgeFeedResponse>? existingTask = null;
        var myTcs = new TaskCompletionSource<BridgeFeedResponse>(TaskCreationOptions.RunContinuationsAsynchronously);

        lock (_inFlightRequests)
        {
            if (_inFlightRequests.TryGetValue(dedupeKey, out var found))
            {
                existingTask = found;
            }
            else
            {
                _inFlightRequests[dedupeKey] = myTcs.Task;
            }
        }

        if (existingTask is not null)
        {
            _logger.LogInformation("Coalescing duplicate bridge request {DedupeKey} with in-flight execution.", dedupeKey);
            try
            {
                return await existingTask.WaitAsync(ct);
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested)
            {
                throw;
            }
        }

        try
        {
            var response = await ExecuteFeedCoreAsync(request, username, userId, ct);
            if (response.Success && _cache is not null)
            {
                _cache.Set(responseCacheKey, response, ResponseCacheTtl);
            }
            myTcs.TrySetResult(response);
            return response;
        }
        catch (Exception ex)
        {
            myTcs.TrySetException(ex);
            throw;
        }
        finally
        {
            _inFlightRequests.TryRemove(dedupeKey, out _);
        }
    }

    private async Task<BridgeFeedResponse> ExecuteFeedCoreAsync(
        BridgeFeedRequest request,
        string? username,
        string? userId,
        CancellationToken ct)
    {
        var sw = Stopwatch.StartNew();
        var requestDeadline = DateTime.UtcNow.Add(JobTimeout);
        var attemptedDevices = new HashSet<string>();
        BridgeFeedResponse? lastFailure = null;

        while (DateTime.UtcNow < requestDeadline)
        {
            ct.ThrowIfCancellationRequested();
            FeedBridgeJob? job = null;
            FeedBridgeAccountState? account = null;
            bool shouldWaitAndRetry = false;
            await SelectionGate.WaitAsync(ct);
            try
            {
                await ReleaseStaleAssignmentsAsync(ct);

                // Prevent dispatching to multiple devices if a job for the same target / request is ALREADY active
                var existingActiveJob = await _db.FeedBridgeJobs
                    .Where(j =>
                        (j.Status == FeedBridgeJobStatus.Assigned || j.Status == FeedBridgeJobStatus.Running) &&
                        j.ExpiresAt > DateTime.UtcNow &&
                        ((!string.IsNullOrWhiteSpace(request.RequestId) && j.ExternalRequestId == request.RequestId.Trim()) ||
                         (!string.IsNullOrWhiteSpace(username) && j.TargetUsername == username) ||
                         (!string.IsNullOrWhiteSpace(userId) && j.TargetUserId == userId)))
                    .OrderByDescending(j => j.CreatedAt)
                    .FirstOrDefaultAsync(ct);

                if (existingActiveJob is not null)
                {
                    _logger.LogInformation("Found active in-flight bridge job {JobId} for target {Target}; joining active job instead of dispatching to another device.",
                        existingActiveJob.Id, username ?? userId);
                    job = existingActiveJob;
                    if (job.AssignedAccountStateId is { } existingStateId)
                    {
                        account = await _db.FeedBridgeAccountStates.FirstOrDefaultAsync(a => a.Id == existingStateId, ct);
                    }
                }
                else
                {
                    var selected = await SelectAccountAsync(ct, attemptedDevices.ToArray());
                    if (selected is null)
                    {
                        // Check if candidate devices are online but currently busy with in-flight jobs
                        var hasOnlineDevices = await HasOnlineBridgeDevicesAsync(ct, attemptedDevices.ToArray());
                        if (hasOnlineDevices)
                        {
                            shouldWaitAndRetry = true;
                        }
                        else
                        {
                            return lastFailure ?? Fail("NO_ACTIVE_SESSION", await BuildNoActiveSessionMessageAsync(ct));
                        }
                    }
                    else
                    {
                        account = selected;
                        attemptedDevices.Add(account.DeviceId);
                        var now = DateTime.UtcNow;
                        var hasAlternative = await HasOnlineBridgeDevicesAsync(ct, attemptedDevices.ToArray());
                        // Initial pickup deadline for device to poll (extended once device transitions to Running):
                        var pickupDeadline = hasAlternative ? now.Add(PickupTimeout) : requestDeadline;
                        if (pickupDeadline > requestDeadline) pickupDeadline = requestDeadline;
                        account.IsBusy = true;
                        account.LastUsedAt = now;
                        account.UpdatedAt = now;

                        if (_db.Entry(account).State == EntityState.Detached)
                        {
                            _db.FeedBridgeAccountStates.Attach(account);
                        }
                        _db.Entry(account).Property(a => a.IsBusy).IsModified = true;
                        _db.Entry(account).Property(a => a.LastUsedAt).IsModified = true;
                        _db.Entry(account).Property(a => a.UpdatedAt).IsModified = true;

                        var dev = await _db.FeedBridgeDeviceStates.FirstOrDefaultAsync(d =>
                            d.AppId == account.AppId && d.DeviceId == account.DeviceId && d.InstallationId == account.InstallationId, ct);
                        if (dev is not null)
                        {
                            dev.LastUsedAt = now;
                            dev.UpdatedAt = now;
                        }

                        job = new FeedBridgeJob
                        {
                            ExternalRequestId = string.IsNullOrWhiteSpace(request.RequestId) ? null : request.RequestId.Trim(),
                            ClientName = string.IsNullOrWhiteSpace(request.Client) ? "GetIGFeed" : request.Client.Trim(),
                            TargetUsername = username,
                            TargetUserId = userId,
                            Limit = Math.Clamp(request.Limit, 1, 50),
                            MaxId = string.IsNullOrWhiteSpace(request.MaxId) ? null : request.MaxId.Trim(),
                            IncludeStories = request.IncludeStories,
                            Status = FeedBridgeJobStatus.Assigned,
                            AssignedAccountId = account.AccountId,
                            AssignedAccountStateId = account.Id,
                            AssignedDeviceId = account.DeviceId,
                            AssignedInstallationId = account.InstallationId,
                            AssignedAt = now,
                            ExpiresAt = pickupDeadline,
                            Attempt = attemptedDevices.Count,
                            RequestJson = JsonSerializer.Serialize(request, JsonOptions),
                            UpdatedAt = now
                        };
                        _db.FeedBridgeJobs.Add(job);
                        await _db.SaveChangesAsync(ct);
                        _db.Entry(account).State = EntityState.Detached;
                        if (dev is not null) _db.Entry(dev).State = EntityState.Detached;
                        _logger.LogInformation("Bridge job {JobId} attempt {Attempt} assigned to device {DeviceId}.",
                            job.Id, job.Attempt, job.AssignedDeviceId);
                        SignalDevicePoll(account.AppId, account.DeviceId, account.InstallationId);
                    }
                }
            }
            finally { SelectionGate.Release(); }

            if (shouldWaitAndRetry || job is null)
            {
                // Give in-flight jobs a moment to complete before retrying selection
                await Task.Delay(350, ct);
                continue;
            }

            var runningSource = _activeJobRunningSignals.GetOrAdd(job.Id, _ => new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously));
            var completionSource = _activeJobCompletions.GetOrAdd(job.Id, _ => new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously));
            try
            {
                try
                {
                    // Phase 1: Wait for device to pick up the job (status -> Running) or complete/fail early
                    var pickupRemaining = job.ExpiresAt - DateTime.UtcNow;
                    if (pickupRemaining > TimeSpan.Zero && !completionSource.Task.IsCompleted && !runningSource.Task.IsCompleted)
                    {
                        using var pickupCts = new CancellationTokenSource(pickupRemaining);
                        using var linkedCts = CancellationTokenSource.CreateLinkedTokenSource(ct, pickupCts.Token);
                        try
                        {
                            await Task.WhenAny(completionSource.Task, runningSource.Task).WaitAsync(linkedCts.Token);
                        }
                        catch (OperationCanceledException) when (!ct.IsCancellationRequested)
                        {
                            // Pickup deadline reached without device claiming the job
                        }
                    }

                    // Phase 2: If the job was picked up (Running), wait for completion up to the extended running deadline
                    if (!completionSource.Task.IsCompleted)
                    {
                        await ReloadJobUnderGateAsync(job, ct);
                        if (job.Status == FeedBridgeJobStatus.Running)
                        {
                            var runningRemaining = job.ExpiresAt - DateTime.UtcNow;
                            if (runningRemaining > TimeSpan.Zero)
                            {
                                using var runTimeoutCts = new CancellationTokenSource(runningRemaining);
                                using var runLinkedCts = CancellationTokenSource.CreateLinkedTokenSource(ct, runTimeoutCts.Token);
                                try
                                {
                                    await completionSource.Task.WaitAsync(runLinkedCts.Token);
                                }
                                catch (OperationCanceledException) when (!ct.IsCancellationRequested)
                                {
                                    // Running deadline reached
                                }
                            }
                        }
                    }

                    // Timeout and completion can cross; inspect/update the persisted winner under SelectionGate.
                    var resolvedAccountUsername = await MarkTimedOutAsync(job, ct);
                    if (job.Status == FeedBridgeJobStatus.Completed)
                    {
                        object? data = string.IsNullOrWhiteSpace(job.ResponseJson) ? null
                            : JsonSerializer.Deserialize<object>(job.ResponseJson, JsonOptions);
                        string? returnedAccountUsername = !string.IsNullOrWhiteSpace(resolvedAccountUsername)
                            ? resolvedAccountUsername
                            : account?.InstagramUsername;
                        return new BridgeFeedResponse(true, "android-device", job.Id,
                            job.AssignedDeviceId, returnedAccountUsername, sw.ElapsedMilliseconds, data);
                    }
                }
                catch (OperationCanceledException) when (ct.IsCancellationRequested)
                {
                    await CancelJobAsync(job);
                    throw;
                }
            }
            finally
            {
                _activeJobRunningSignals.TryRemove(job.Id, out _);
                _activeJobCompletions.TryRemove(job.Id, out _);
            }

            if (job.ErrorCode == "IG_PRIVATE_PROFILE")
            {
                object? privateData = string.IsNullOrWhiteSpace(job.ResponseJson) ? null
                    : JsonSerializer.Deserialize<object>(job.ResponseJson, JsonOptions);
                return new BridgeFeedResponse(
                    true,
                    "android-device",
                    job.Id,
                    job.AssignedDeviceId,
                    account?.InstagramUsername,
                    sw.ElapsedMilliseconds,
                    Data: privateData,
                    Code: "IG_PRIVATE_PROFILE",
                    Message: job.ErrorMessage ?? "Target Instagram account is private.");
            }
            lastFailure = Fail(job.ErrorCode ?? "JOB_FAILED",
                job.ErrorMessage ?? "Feed bridge job failed.", job.Id);
            if (job.ErrorCode is "INVALID_REQUEST" or "INVALID_TARGET") return lastFailure;
            _logger.LogInformation("Bridge job {JobId} failed with {Code}; trying another active device.",
                job.Id, job.ErrorCode);
        }

        return lastFailure ?? Fail("JOB_TIMEOUT", "No Android device returned feed before the request timeout.");
    }

    private async Task CancelJobAsync(FeedBridgeJob job)
    {
        await SelectionGate.WaitAsync();
        try
        {
            await _db.Entry(job).ReloadAsync(CancellationToken.None);
            if (job.Status is not (FeedBridgeJobStatus.Assigned or FeedBridgeJobStatus.Running)) return;
            job.Status = FeedBridgeJobStatus.Cancelled;
            job.CompletedAt = job.UpdatedAt = DateTime.UtcNow;
            if (job.AssignedAccountStateId is { } stateId)
            {
                var account = await LoadFreshAccountStateAsync(stateId, CancellationToken.None);
                if (account is not null)
                {
                    account.IsBusy = false;
                    account.UpdatedAt = DateTime.UtcNow;
                    _db.Entry(account).Property(a => a.IsBusy).IsModified = true;
                }
            }
            await _db.SaveChangesAsync(CancellationToken.None);
        }
        finally { SelectionGate.Release(); }
    }

    public async Task<BridgeHeartbeatResponse> HeartbeatAsync(Guid? userId, string appId, BridgeHeartbeatRequest request, CancellationToken ct)
    {
        List<Guid>? cancelledJobIds = null;
        await SelectionGate.WaitAsync(ct);
        try
        {
            var now = DateTime.UtcNow;
            var deviceId = CleanRequired(request.DeviceId);
            var installationId = CleanRequired(request.InstallationId);

            var device = await _db.FeedBridgeDeviceStates.FirstOrDefaultAsync(d =>
                d.AppId == appId &&
                d.DeviceId == deviceId &&
                d.InstallationId == installationId, ct);

            if (device is null)
            {
                device = new FeedBridgeDeviceState
                {
                    AppId = appId,
                    DeviceId = deviceId,
                    InstallationId = installationId,
                    CreatedAt = now
                };
                _db.FeedBridgeDeviceStates.Add(device);
            }

            device.UserId = userId ?? device.UserId;
            device.AppInstanceId = request.AppInstanceId;
            device.DeviceModel = request.DeviceModel;
            device.AndroidVersion = request.AndroidVersion;
            device.AppVersion = request.AppVersion;
            device.LastSeenAt = now;
            device.BridgeEnabled = request.BridgeEnabled;
            if (request.AccessibilityEnabled.HasValue)
                device.AccessibilityEnabled = request.AccessibilityEnabled.Value;
            device.BatteryLevel = request.BatteryLevel;
            device.NetworkType = request.NetworkType;
            device.ActiveAccountUsername = NormalizeUsername(request.ActiveAccountUsername);
            device.LoggedInAccountsJson = request.LoggedInAccounts is null ? device.LoggedInAccountsJson : JsonSerializer.Serialize(request.LoggedInAccounts, JsonOptions);
            device.CapabilitiesJson = request.Capabilities is null ? device.CapabilitiesJson : JsonSerializer.Serialize(request.Capabilities, JsonOptions);
            device.UpdatedAt = now;

            var existingDevice = await _db.Devices.FirstOrDefaultAsync(d =>
                d.AppId == appId && d.DeviceId == deviceId && d.InstallationId == installationId, ct);
            if (existingDevice is not null)
            {
                existingDevice.LastSeenAt = now;
                existingDevice.ActiveAccount = request.ActiveAccountUsername ?? existingDevice.ActiveAccount;
                if (request.LoggedInAccounts is not null)
                    existingDevice.LoggedInAccountsJson = JsonSerializer.Serialize(request.LoggedInAccounts, JsonOptions);
            }

            // An explicit snapshot removes availability for sessions no longer on this device.
            if (request.Accounts is not null)
            {
                var loggedIn = request.Accounts.Where(a => a.IsLoggedIn)
                    .Select(a => NormalizeUsername(a.Username)).ToHashSet();
                var previousAccounts = await _db.FeedBridgeAccountStates.Where(a =>
                    a.AppId == appId && a.DeviceId == deviceId && a.InstallationId == installationId).ToListAsync(ct);
                foreach (var previous in previousAccounts.Where(a => !loggedIn.Contains(a.InstagramUsername)))
                {
                    previous.Status = AccountStatus.SessionExpired;
                    previous.UpdatedAt = now;
                }
            }

            foreach (var reported in request.Accounts ?? new List<BridgeHeartbeatAccountDto>())
            {
                var username = NormalizeUsername(reported.Username);
                if (string.IsNullOrWhiteSpace(username) || !reported.IsLoggedIn) continue;
                var accountId = Guid.TryParse(reported.AccountId, out var parsedId) ? parsedId : (Guid?)null;
                var account = await _db.FeedBridgeAccountStates.FirstOrDefaultAsync(a =>
                    a.AppId == appId &&
                    a.DeviceId == deviceId &&
                    a.InstallationId == installationId &&
                    a.InstagramUsername == username, ct);

                if (account is null)
                {
                    account = new FeedBridgeAccountState
                    {
                        AppId = appId,
                        DeviceId = deviceId,
                        InstallationId = installationId,
                        InstagramUsername = username,
                        CreatedAt = now
                    };
                    _db.FeedBridgeAccountStates.Add(account);
                }

                account.AccountId = accountId ?? account.AccountId;
                account.UserId = userId ?? account.UserId;
                account.InstagramUserId = reported.InstagramUserId ?? account.InstagramUserId;
                account.Status = ParseAccountStatus(reported.Status);
                account.LastValidatedAt = now;
                account.UpdatedAt = now;
                if (account.Status == AccountStatus.Active)
                {
                    account.LastErrorCode = null;
                    account.LastErrorMessage = null;
                    account.CooldownUntil = null;
                    var hasActiveJob = await _db.FeedBridgeJobs.AnyAsync(j =>
                        j.AssignedAccountStateId == account.Id &&
                        (j.Status == FeedBridgeJobStatus.Assigned || j.Status == FeedBridgeJobStatus.Running) &&
                        j.ExpiresAt > now, ct);
                    if (!hasActiveJob)
                    {
                        account.IsBusy = false;
                    }
                }
            }

            if (device.BridgeEnabled)
            {
                var hasActiveDeviceJob = await _db.FeedBridgeJobs.AnyAsync(j =>
                    j.AssignedDeviceId == deviceId &&
                    j.AssignedInstallationId == installationId &&
                    (j.Status == FeedBridgeJobStatus.Assigned || j.Status == FeedBridgeJobStatus.Running) &&
                    j.ExpiresAt > now, ct);
                if (!hasActiveDeviceJob)
                {
                    device.CooldownUntil = null;
                }
            }

            if (!request.BridgeEnabled)
            {
                var assignedJobs = await _db.FeedBridgeJobs.Where(j =>
                    j.AssignedDeviceId == deviceId && j.AssignedInstallationId == installationId &&
                    (j.Status == FeedBridgeJobStatus.Assigned || j.Status == FeedBridgeJobStatus.Running) &&
                    _db.FeedBridgeAccountStates.Any(a => a.Id == j.AssignedAccountStateId && a.AppId == appId)).ToListAsync(ct);
                foreach (var job in assignedJobs)
                {
                    job.Status = FeedBridgeJobStatus.Cancelled;
                    job.ErrorCode = "DEVICE_OFFLINE";
                    job.ErrorMessage = "Bridge mode was disabled on the assigned device.";
                    job.CompletedAt = job.UpdatedAt = now;
                    await ReleaseAssignedAccountAsync(job, false, job.ErrorCode, job.ErrorMessage, ct);
                    (cancelledJobIds ??= new List<Guid>()).Add(job.Id);
                }
            }

            await _db.SaveChangesAsync(ct);

            var pendingJobs = await _db.FeedBridgeJobs.CountAsync(j =>
                j.AssignedDeviceId == deviceId &&
                j.AssignedInstallationId == installationId &&
                (j.Status == FeedBridgeJobStatus.Assigned || j.Status == FeedBridgeJobStatus.Running), ct);

            var intervalSec = Math.Max(1, device.ScreenCastIntervalSeconds);
            return new BridgeHeartbeatResponse(true, now, pendingJobs, device.ScreenCastEnabled, intervalSec);
        }
        finally
        {
            SelectionGate.Release();
            if (cancelledJobIds is not null)
            {
                foreach (var id in cancelledJobIds) SignalJobCompletion(id);
            }
        }
    }

    public Task<BridgeJobDto?> PollAsync(string appId, string deviceId, string installationId, CancellationToken ct) =>
        PollAsync(appId, deviceId, installationId, null, ct);

    public async Task<BridgeJobDto?> PollAsync(string appId, string deviceId, string installationId, TimeSpan? waitTimeout, CancellationToken ct)
    {
        var job = await TryFetchAssignedJobAsync(appId, deviceId, installationId, ct);
        if (job != null || waitTimeout == null || waitTimeout <= TimeSpan.Zero)
        {
            return job;
        }

        var waiter = RegisterDeviceWaiter(appId, deviceId, installationId);
        try
        {
            using var timeoutCts = new CancellationTokenSource(waitTimeout.Value);
            using var linkedCts = CancellationTokenSource.CreateLinkedTokenSource(ct, timeoutCts.Token);
            try
            {
                await waiter.Task.WaitAsync(linkedCts.Token);
            }
            catch (OperationCanceledException) when (!ct.IsCancellationRequested)
            {
                return null;
            }
        }
        finally
        {
            UnregisterDeviceWaiter(appId, deviceId, installationId, waiter);
        }

        return await TryFetchAssignedJobAsync(appId, deviceId, installationId, ct);
    }

    private async Task<BridgeJobDto?> TryFetchAssignedJobAsync(string appId, string deviceId, string installationId, CancellationToken ct)
    {
        await SelectionGate.WaitAsync(ct);
        try
        {
            var now = DateTime.UtcNow;
            var job = await _db.FeedBridgeJobs
                .Where(j =>
                    j.AssignedDeviceId == deviceId &&
                    j.AssignedInstallationId == installationId &&
                    j.Status == FeedBridgeJobStatus.Assigned &&
                    _db.FeedBridgeAccountStates.Any(a => a.Id == j.AssignedAccountStateId && a.AppId == appId) &&
                    _db.FeedBridgeDeviceStates.Any(d => d.AppId == appId && d.DeviceId == deviceId &&
                        d.InstallationId == installationId && d.BridgeEnabled) &&
                    j.ExpiresAt > now)
                .OrderBy(j => j.CreatedAt)
                .FirstOrDefaultAsync(ct);

            if (job is null) return null;

            job.Status = FeedBridgeJobStatus.Running;
            job.UpdatedAt = now;
            var runningDeadline = now.AddSeconds(20);
            var maxDeadline = job.CreatedAt.Add(JobTimeout);
            if (runningDeadline > maxDeadline) runningDeadline = maxDeadline;
            if (job.ExpiresAt < runningDeadline)
            {
                job.ExpiresAt = runningDeadline;
            }
            await _db.SaveChangesAsync(ct);
            SignalJobRunning(job.Id);

            string? accountUsername = null;
            if (job.AssignedAccountStateId is { } stateId)
            {
                accountUsername = await _db.FeedBridgeAccountStates.AsNoTracking()
                    .Where(a => a.Id == stateId)
                    .Select(a => a.InstagramUsername)
                    .FirstOrDefaultAsync(ct);
            }

            return new BridgeJobDto(job.Id, job.TargetUsername, job.TargetUserId, job.Limit, job.MaxId,
                job.IncludeStories, job.ExpiresAt, job.AssignedAccountId, accountUsername);
        }
        finally { SelectionGate.Release(); }
    }

    public async Task<BridgeJobResultDto> CompleteAsync(Guid id, string appId, string deviceId, CompleteBridgeJobRequest request, CancellationToken ct)
    {
        Guid? completedJobId = null;
        await SelectionGate.WaitAsync(ct);
        try
        {
            var job = await FindDeviceJobAsync(id, appId, deviceId, ct);
            if (job is null)
            {
                var existing = await _db.FeedBridgeJobs.AsNoTracking().FirstOrDefaultAsync(j =>
                    j.Id == id && j.AssignedDeviceId == deviceId, ct);
                if (existing is not null)
                {
                    _logger.LogWarning("Bridge job {JobId} completion arrived after status {Status} (ExpiresAt {ExpiresAt})",
                        id, existing.Status, existing.ExpiresAt);
                    return new BridgeJobResultDto(false, existing.Status.ToString());
                }
                return new BridgeJobResultDto(false, "NotFound");
            }

            var now = DateTime.UtcNow;
            var hasItems = request.Data.ValueKind == JsonValueKind.Object &&
                request.Data.TryGetProperty("items", out var items) &&
                items.ValueKind == JsonValueKind.Array &&
                items.GetArrayLength() > 0;
            var isPrivateProfile = IsPrivateProfileData(request.Data);

            if (!hasItems && !isPrivateProfile)
            {
                job.Status = FeedBridgeJobStatus.Failed;
                job.ErrorCode = "IG_EMPTY_FEED";
                job.ErrorMessage = "Android device returned no feed items.";
                job.CompletedAt = job.UpdatedAt = now;
                await ReleaseAssignedAccountAsync(job, false, job.ErrorCode, job.ErrorMessage, ct);
                await _db.SaveChangesAsync(ct);
                completedJobId = job.Id;
                return new BridgeJobResultDto(true, job.Status.ToString());
            }
            if (!string.IsNullOrWhiteSpace(job.TargetUsername) &&
                request.Data.TryGetProperty("profile", out var prof) &&
                prof.ValueKind == JsonValueKind.Object &&
                prof.TryGetProperty("username", out var pUser) &&
                pUser.ValueKind == JsonValueKind.String)
            {
                var returnedUsername = pUser.GetString();
                if (!string.IsNullOrWhiteSpace(returnedUsername) &&
                    !string.Equals(returnedUsername, job.TargetUsername, StringComparison.OrdinalIgnoreCase))
                {
                    _logger.LogWarning("Bridge job {JobId} profile username mismatch: expected {Expected}, got {Got}",
                        job.Id, job.TargetUsername, returnedUsername);
                    job.Status = FeedBridgeJobStatus.Failed;
                    job.ErrorCode = "IG_PROFILE_MISMATCH";
                    job.ErrorMessage = $"Device returned profile @{returnedUsername} for target @{job.TargetUsername}.";
                    job.CompletedAt = job.UpdatedAt = now;
                    await ReleaseAssignedAccountAsync(job, false, job.ErrorCode, job.ErrorMessage, ct);
                    await _db.SaveChangesAsync(ct);
                    completedJobId = job.Id;
                    return new BridgeJobResultDto(true, job.Status.ToString());
                }
            }
            if (!string.IsNullOrWhiteSpace(request.ResolvedAccountUsername))
            {
                var resolvedUsername = NormalizeUsername(request.ResolvedAccountUsername);
                var resolvedAccount = await _db.FeedBridgeAccountStates.FirstOrDefaultAsync(a =>
                    a.AppId == appId && a.DeviceId == deviceId && a.InstagramUsername == resolvedUsername, ct);
                if (resolvedAccount is not null)
                {
                    job.AssignedAccountId = resolvedAccount.AccountId;
                    job.AssignedAccountStateId = resolvedAccount.Id;
                    resolvedAccount.LastUsedAt = now;
                    resolvedAccount.UpdatedAt = now;
                }
            }
            job.ResponseJson = JsonSerializer.Serialize(request.Data, JsonOptions);
            job.CompletedAt = now;
            job.UpdatedAt = now;
            if (!hasItems && isPrivateProfile)
            {
                job.Status = FeedBridgeJobStatus.Failed;
                job.ErrorCode = "IG_PRIVATE_PROFILE";
                job.ErrorMessage = "Target Instagram account is private.";
                await ReleaseAssignedAccountAsync(job, false, job.ErrorCode, job.ErrorMessage, ct);
                await _db.SaveChangesAsync(ct);
                completedJobId = job.Id;
                return new BridgeJobResultDto(true, job.Status.ToString());
            }
            job.Status = FeedBridgeJobStatus.Completed;
            job.ErrorCode = null;
            job.ErrorMessage = null;
            await ReleaseAssignedAccountAsync(job, success: true, errorCode: null, errorMessage: null, ct);
            await _db.SaveChangesAsync(ct);
            completedJobId = job.Id;
            return new BridgeJobResultDto(true, job.Status.ToString());
        }
        finally
        {
            SelectionGate.Release();
            if (completedJobId is { } doneId) SignalJobCompletion(doneId);
        }
    }

    public async Task<BridgeJobResultDto> FailAsync(Guid id, string appId, string deviceId, FailBridgeJobRequest request, CancellationToken ct)
    {
        Guid? failedJobId = null;
        await SelectionGate.WaitAsync(ct);
        try
        {
            var job = await FindDeviceJobAsync(id, appId, deviceId, ct);
            if (job is null)
            {
                var existing = await _db.FeedBridgeJobs.AsNoTracking().FirstOrDefaultAsync(j =>
                    j.Id == id && j.AssignedDeviceId == deviceId, ct);
                if (existing is not null)
                {
                    _logger.LogWarning("Bridge job {JobId} completion arrived after status {Status} (ExpiresAt {ExpiresAt})",
                        id, existing.Status, existing.ExpiresAt);
                    return new BridgeJobResultDto(false, existing.Status.ToString());
                }
                return new BridgeJobResultDto(false, "NotFound");
            }

            var now = DateTime.UtcNow;
            job.Status = FeedBridgeJobStatus.Failed;
            job.ErrorCode = request.Code;
            job.ErrorMessage = request.Message;
            job.CompletedAt = now;
            job.UpdatedAt = now;
            await ReleaseAssignedAccountAsync(job, success: false, errorCode: request.Code, errorMessage: request.Message, ct);
            await _db.SaveChangesAsync(ct);
            failedJobId = job.Id;
            return new BridgeJobResultDto(true, job.Status.ToString());
        }
        finally
        {
            SelectionGate.Release();
            if (failedJobId is { } doneId) SignalJobCompletion(doneId);
        }
    }

    public async Task SweepExpiredAsync(CancellationToken ct)
    {
        await SelectionGate.WaitAsync(ct);
        try
        {
            var now = DateTime.UtcNow;
            var expired = await _db.FeedBridgeJobs
                .Where(j => (j.Status == FeedBridgeJobStatus.Assigned || j.Status == FeedBridgeJobStatus.Running) && j.ExpiresAt <= now)
                .ToListAsync(ct);

            foreach (var job in expired)
            {
                job.Status = FeedBridgeJobStatus.TimedOut;
                job.ErrorCode = "JOB_TIMEOUT";
                job.ErrorMessage = "Bridge job expired before device completed it.";
                job.CompletedAt = now;
                job.UpdatedAt = now;
                await ReleaseAssignedAccountAsync(job, success: false, errorCode: job.ErrorCode, errorMessage: job.ErrorMessage, ct);
            }

            if (expired.Count > 0)
            {
                await _db.SaveChangesAsync(ct);
                _logger.LogInformation("Feed bridge sweep timed out {Count} job(s).", expired.Count);
            }
        }
        finally { SelectionGate.Release(); }
    }

    private async Task<FeedBridgeAccountState?> SelectAccountAsync(CancellationToken ct, string[]? excludedDeviceIds = null)
    {
        var now = DateTime.UtcNow;
        var onlineAfter = now.Subtract(OnlineWindow);
        var excluded = (excludedDeviceIds ?? Array.Empty<string>()).ToList();

        // Require a recent heartbeat and capacity to execute, without moving
        // account sessions between devices or installations.
        var onlineDevices = _db.FeedBridgeDeviceStates
            .Where(d => d.BridgeEnabled && d.LastSeenAt >= onlineAfter && !excluded.Contains(d.DeviceId) &&
                (d.CooldownUntil == null || d.CooldownUntil <= now) &&
                !_db.FeedBridgeJobs.Any(j =>
                    j.AssignedDeviceId == d.DeviceId &&
                    j.AssignedInstallationId == d.InstallationId &&
                    (j.Status == FeedBridgeJobStatus.Assigned || j.Status == FeedBridgeJobStatus.Running) &&
                    j.ExpiresAt > now));

        return await _db.FeedBridgeAccountStates
            .Where(a => a.Status == AccountStatus.Active && !a.IsBusy &&
                a.LastValidatedAt >= onlineAfter &&
                (a.CooldownUntil == null || a.CooldownUntil <= now))
            .Join(onlineDevices,
                a => new { a.AppId, a.DeviceId, a.InstallationId },
                d => new { d.AppId, d.DeviceId, d.InstallationId },
                (a, d) => new { Account = a, Device = d })
            // Rotate devices independently of how many accounts they hold, then
            // rotate accounts on the selected device. Assignment updates LastUsedAt
            // under SelectionGate, so failures also advance both rotations.
            .OrderBy(x => x.Device.LastUsedAt ?? _db.FeedBridgeAccountStates
                .Where(a => a.AppId == x.Device.AppId && a.DeviceId == x.Device.DeviceId &&
                    a.InstallationId == x.Device.InstallationId)
                .Max(a => a.LastUsedAt) ?? DateTime.MinValue)
            .ThenBy(x => x.Device.CreatedAt)
            .ThenBy(x => x.Device.Id)
            .ThenBy(x => x.Account.LastUsedAt ?? DateTime.MinValue)
            .ThenBy(x => x.Account.CreatedAt)
            .ThenBy(x => x.Account.Id)
            .Select(x => x.Account)
            .FirstOrDefaultAsync(ct);
    }

    private async Task<bool> HasOnlineBridgeDevicesAsync(CancellationToken ct, string[]? excludedDeviceIds = null)
    {
        var now = DateTime.UtcNow;
        var onlineAfter = now.Subtract(OnlineWindow);
        var excluded = (excludedDeviceIds ?? Array.Empty<string>()).ToList();

        return await _db.FeedBridgeDeviceStates.AsNoTracking()
            .AnyAsync(d =>
                d.BridgeEnabled &&
                d.LastSeenAt >= onlineAfter &&
                !excluded.Contains(d.DeviceId) &&
                (d.CooldownUntil == null || d.CooldownUntil <= now) &&
                _db.FeedBridgeAccountStates.Any(a =>
                    a.AppId == d.AppId &&
                    a.DeviceId == d.DeviceId &&
                    a.InstallationId == d.InstallationId &&
                    a.Status == AccountStatus.Active &&
                    (a.CooldownUntil == null || a.CooldownUntil <= now)),
                ct);
    }

    private async Task ReleaseStaleAssignmentsAsync(CancellationToken ct)
    {
        var now = DateTime.UtcNow;
        var staleJobs = await _db.FeedBridgeJobs
            .Where(j => (j.Status == FeedBridgeJobStatus.Assigned || j.Status == FeedBridgeJobStatus.Running) && j.ExpiresAt <= now)
            .ToListAsync(ct);

        foreach (var job in staleJobs)
        {
            job.Status = FeedBridgeJobStatus.TimedOut;
            job.ErrorCode = "JOB_TIMEOUT";
            job.ErrorMessage = "Bridge job expired before device completed it.";
            job.CompletedAt = now;
            job.UpdatedAt = now;
            await ReleaseAssignedAccountAsync(job, success: false, errorCode: job.ErrorCode, errorMessage: job.ErrorMessage, ct);
        }

        var staleBusyBefore = now.Subtract(TimeSpan.FromMinutes(2));
        var staleBusyAccounts = await _db.FeedBridgeAccountStates
            .Where(a => a.IsBusy && a.UpdatedAt <= staleBusyBefore)
            .ToListAsync(ct);
        foreach (var account in staleBusyAccounts)
        {
            account.IsBusy = false;
            account.UpdatedAt = now;
        }

        if (staleJobs.Count > 0 || staleBusyAccounts.Count > 0)
        {
            await _db.SaveChangesAsync(ct);
            _logger.LogInformation("Feed bridge released {JobCount} stale job(s) and {AccountCount} stale busy account(s).",
                staleJobs.Count, staleBusyAccounts.Count);
        }
    }

    private async Task<string> BuildNoActiveSessionMessageAsync(CancellationToken ct)
    {
        var now = DateTime.UtcNow;
        var onlineAfter = now.Subtract(OnlineWindow);
        var deviceCount = await _db.FeedBridgeDeviceStates.CountAsync(ct);
        var onlineDeviceCount = await _db.FeedBridgeDeviceStates.CountAsync(d =>
            d.BridgeEnabled && d.LastSeenAt >= onlineAfter && (d.CooldownUntil == null || d.CooldownUntil <= now), ct);
        var accountCount = await _db.FeedBridgeAccountStates.CountAsync(ct);
        var activeAccountCount = await _db.FeedBridgeAccountStates.CountAsync(a => a.Status == AccountStatus.Active, ct);
        var availableAccountCount = await _db.FeedBridgeAccountStates.CountAsync(a =>
            a.Status == AccountStatus.Active &&
            !a.IsBusy &&
            (a.CooldownUntil == null || a.CooldownUntil <= now), ct);
        var joinedAvailableAccountCount = await _db.FeedBridgeAccountStates
            .Where(a =>
                a.Status == AccountStatus.Active &&
                !a.IsBusy &&
                (a.CooldownUntil == null || a.CooldownUntil <= now))
            .Join(
                _db.FeedBridgeDeviceStates.Where(d =>
                    d.BridgeEnabled &&
                    d.LastSeenAt >= onlineAfter &&
                    (d.CooldownUntil == null || d.CooldownUntil <= now)),
                a => new { a.AppId, a.DeviceId, a.InstallationId },
                d => new { d.AppId, d.DeviceId, d.InstallationId },
                (a, _) => a)
            .CountAsync(ct);

        return "No active Android device with a valid Instagram session is available. " +
               $"Diagnostics: devices={deviceCount}, onlineDevices={onlineDeviceCount}, " +
               $"accounts={accountCount}, activeAccounts={activeAccountCount}, " +
               $"availableAccounts={availableAccountCount}, joinedAvailableAccounts={joinedAvailableAccountCount}.";
    }

    private async Task ReloadJobUnderGateAsync(FeedBridgeJob job, CancellationToken ct)
    {
        await SelectionGate.WaitAsync(ct);
        try
        {
            await _db.Entry(job).ReloadAsync(ct);
        }
        finally { SelectionGate.Release(); }
    }

    private async Task<string?> MarkTimedOutAsync(FeedBridgeJob job, CancellationToken ct)
    {
        await SelectionGate.WaitAsync(ct);
        try
        {
            await _db.Entry(job).ReloadAsync(ct);
            if (job.Status is FeedBridgeJobStatus.Assigned or FeedBridgeJobStatus.Running &&
                job.ExpiresAt <= DateTime.UtcNow)
            {
                job.Status = FeedBridgeJobStatus.TimedOut;
                job.ErrorCode = "JOB_TIMEOUT";
                job.ErrorMessage = "Android device did not complete the feed job before timeout.";
                job.CompletedAt = DateTime.UtcNow;
                job.UpdatedAt = DateTime.UtcNow;
                await ReleaseAssignedAccountAsync(job, success: false, errorCode: job.ErrorCode, errorMessage: job.ErrorMessage, ct);
                await _db.SaveChangesAsync(ct);
            }

            if (job.Status == FeedBridgeJobStatus.Completed && job.AssignedAccountStateId is { } completedStateId)
            {
                var completedAcc = await _db.FeedBridgeAccountStates.AsNoTracking()
                    .FirstOrDefaultAsync(a => a.Id == completedStateId, ct);
                return completedAcc?.InstagramUsername;
            }
            return null;
        }
        finally { SelectionGate.Release(); }
    }

    /// <summary>
    /// Reloads an already-tracked account state so concurrent DB updates (such as IsBusy) are not masked by stale OriginalValues.
    /// </summary>
    private async Task<FeedBridgeAccountState?> LoadFreshAccountStateAsync(Guid stateId, CancellationToken ct)
    {
        var tracked = _db.FeedBridgeAccountStates.Local.FirstOrDefault(a => a.Id == stateId);
        if (tracked is not null && _db.Entry(tracked).State != EntityState.Added)
        {
            await _db.Entry(tracked).ReloadAsync(ct);
        }

        return tracked ?? await _db.FeedBridgeAccountStates.FirstOrDefaultAsync(a => a.Id == stateId, ct);
    }

    private async Task ReleaseAssignedAccountAsync(FeedBridgeJob job, bool success, string? errorCode, string? errorMessage, CancellationToken ct)
    {
        if (job.AssignedAccountStateId is not { } stateId) return;
        var account = await LoadFreshAccountStateAsync(stateId, ct);
        if (account is null) return;

        account.IsBusy = false;
        account.UpdatedAt = DateTime.UtcNow;
        _db.Entry(account).Property(a => a.IsBusy).IsModified = true;
        if (success)
        {
            account.FailureCount = 0;
            account.LastErrorCode = null;
            account.LastErrorMessage = null;
            return;
        }

        account.LastErrorCode = errorCode;
        account.LastErrorMessage = errorMessage;
        if (errorCode == "DEVICE_OFFLINE") return; // Turning the switch off is not a session failure.
        if (errorCode is "IG_ACCOUNT_SUSPENDED")
        {
            account.FailureCount += 1;
            account.Status = AccountStatus.Suspended;
        }
        else if (errorCode is "IG_SESSION_EXPIRED")
        {
            account.FailureCount += 1;
            account.Status = AccountStatus.SessionExpired;
        }
        else if (errorCode is "IG_CHECKPOINT_REQUIRED")
        {
            account.FailureCount += 1;
            account.Status = AccountStatus.Checkpoint;
        }
        else if (errorCode is "IG_CAPTCHA_REQUIRED")
        {
            account.FailureCount += 1;
            account.Status = AccountStatus.Captcha;
        }
        else if (errorCode is "IG_RATE_LIMITED")
        {
            account.FailureCount += 1;
            account.CooldownUntil = DateTime.UtcNow.AddMinutes(30);
        }
        else if (errorCode is "IG_EMPTY_FEED" or "IG_TARGET_NOT_FOUND" or "IG_PRIVATE_PROFILE" or "INVALID_TARGET")
        {
            account.CooldownUntil = null;
        }
        else
        {
            account.FailureCount += 1;
            account.CooldownUntil = DateTime.UtcNow.AddMinutes(Math.Min(10, Math.Max(2, account.FailureCount)));
        }
    }

    private async Task<FeedBridgeJob?> FindDeviceJobAsync(Guid id, string appId, string deviceId, CancellationToken ct) =>
        await _db.FeedBridgeJobs.FirstOrDefaultAsync(j => j.Id == id && j.AssignedDeviceId == deviceId &&
            (j.Status == FeedBridgeJobStatus.Assigned || j.Status == FeedBridgeJobStatus.Running) &&
            j.ExpiresAt > DateTime.UtcNow &&
            _db.FeedBridgeDeviceStates.Any(d => d.AppId == appId && d.DeviceId == deviceId &&
                d.InstallationId == j.AssignedInstallationId && d.BridgeEnabled) &&
            _db.FeedBridgeAccountStates.Any(a => a.Id == j.AssignedAccountStateId && a.AppId == appId), ct);

    private static bool IsPrivateProfileData(JsonElement data) =>
        data.ValueKind == JsonValueKind.Object &&
        data.TryGetProperty("profile", out var profile) &&
        profile.ValueKind == JsonValueKind.Object &&
        profile.TryGetProperty("isPrivate", out var isPrivate) &&
        isPrivate.ValueKind == JsonValueKind.True;

    private static BridgeFeedResponse Fail(string code, string message, Guid? jobId = null) =>
        new(false, "android-device", jobId, Code: code, Message: message);

    private static string? NormalizeUsername(string? value)
    {
        if (string.IsNullOrWhiteSpace(value)) return null;
        return value.Trim().TrimStart('@').Split('?', '#')[0].Trim('/').ToLowerInvariant();
    }

    private static string CleanRequired(string value) => value.Trim();

    private static AccountStatus ParseAccountStatus(string? value) =>
        Enum.TryParse<AccountStatus>(value, true, out var status) ? status : AccountStatus.Unknown;

    private static IEnumerable<string> ParseLoggedInUsernames(string? json)
    {
        if (string.IsNullOrWhiteSpace(json)) return Array.Empty<string>();
        try
        {
            return JsonSerializer.Deserialize<List<string>>(json, JsonOptions) ?? new List<string>();
        }
        catch
        {
            return Array.Empty<string>();
        }
    }
}
