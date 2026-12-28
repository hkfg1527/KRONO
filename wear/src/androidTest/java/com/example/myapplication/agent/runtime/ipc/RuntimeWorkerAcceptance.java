package com.example.myapplication.agent.runtime.ipc;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.DeadObjectException;
import android.os.Debug;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;

import com.example.myapplication.agent.ChatSession;
import com.example.myapplication.agent.session.SessionCodec;
import com.example.myapplication.agent.session.SessionSnapshot;
import com.example.myapplication.agent.session.SessionStore;
import com.example.myapplication.agent.toolbox.WorkspaceScriptRegistry;
import com.example.myapplication.agent.toolbox.WorkspaceScriptResult;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Exercises the production Binder and workspace script entry points on a disposable install. */
public final class RuntimeWorkerAcceptance extends Instrumentation {
    private static final String SERVICE = "com.example.myapplication.agent.runtime.ipc.RuntimeWorkerService";
    private static final String DESCRIPTOR = "com.example.myapplication.agent.runtime.ipc.IRuntimeWorker";
    private static final int VERSION = 2;
    private static final int MAX_SNAPSHOT = 768 * 1024;
    private static final long REPLY_MS = 8_000;
    private static final String MODE = "runtime_mode";
    private static final String ROOT = "root_channel";
    private static final String CLI = "cli_extension_enabled";

    private Bundle arguments = new Bundle();

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        if (args != null) arguments = new Bundle(args);
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            require("yes".equals(arguments.getString("disposable")),
                "Refused: pass -e disposable yes on a fresh local test install only");
            switch (arguments.getString("scenario", "closed")) {
                case "closed":
                    noTrustedFixture();
                    break;
                case "authenticated":
                    authenticatedLifecycle();
                    break;
                case "binding100":
                    result.putString("resourceCounts", binding100());
                    break;
                case "realLeaseExpiry":
                    realLeaseExpiry();
                    break;
                case "workspaceScriptProcessLifecycle":
                    workspaceScriptProcessLifecycle();
                    break;
                default:
                    throw new AssertionError("Unknown scenario");
            }
            result.putString("stream", "\nKRONO Worker acceptance passed.\n");
            finish(Activity.RESULT_OK, result);
        } catch (Exception | AssertionError failure) {
            // Do not echo Binder capability data, provider configuration, private files or raw exception text.
            String safe = failure instanceof AssertionError && failure.getMessage() != null
                ? failure.getMessage() : failure.getClass().getSimpleName();
            result.putString("stream", "\nKRONO Worker acceptance failed: " + safe + "\n");
            finish(Activity.RESULT_CANCELED, result);
        }
    }

    private void workspaceScriptProcessLifecycle() throws Exception {
        File workspace = new File(getTargetContext().getCacheDir(), "script-process-" + UUID.randomUUID());
        require(workspace.mkdirs(), "could not prepare an isolated workspace");
        try {
            assertWorkspaceWorkerStops(new File(workspace, "exit"), "exit 23", 5_000, "failed", 23, false);
            assertWorkspaceWorkerStops(new File(workspace, "timeout"), "/system/bin/sleep 15", 2_000,
                "timed_out", null, false);
            assertWorkspaceWorkerStops(new File(workspace, "interrupt"), "/system/bin/sleep 15", 12_000,
                "error", null, true);
        } finally {
            deleteRecursively(workspace);
        }
    }

    private void assertWorkspaceWorkerStops(File workspace, String finish, long timeoutMs, String expectedStatus,
        Integer expectedExit, boolean interrupt) throws Exception {
        File scripts = new File(workspace, "scripts");
        require(scripts.mkdirs(), "could not prepare script fixture");
        File script = new File(scripts, "worker.sh");
        String source = "(\n" +
            "  printf 'worker-out\\n'\n" +
            "  printf 'worker-err\\n' >&2\n" +
            "  printf ready > worker-ready\n" +
            "  i=0\n" +
            "  while [ \"$i\" -lt 180 ]; do\n" +
            "    if [ -e release-worker ]; then printf continued > worker-continued; exit 0; fi\n" +
            "    /system/bin/sleep 0.1\n" +
            "    i=$((i + 1))\n" +
            "  done\n" +
            ") </dev/null &\n" +
            "while [ ! -s worker-ready ]; do /system/bin/sleep 0.02; done\n" +
            "printf 'out\\n'\nprintf 'err\\n' >&2\nprintf written > output-written\n" + finish + "\n";
        Files.write(script.toPath(), source.getBytes(StandardCharsets.UTF_8));

        WorkspaceScriptRegistry registry = new WorkspaceScriptRegistry(workspace);
        require("success".equals(registry.register("worker_job", "scripts/worker.sh", "Process fixture",
            Collections.emptyList(), timeoutMs, Collections.emptyList(),
            WorkspaceScriptRegistry.MAX_OUTPUT_BYTES).getString("status")),
            "could not register process lifecycle fixture");
        long start = SystemClock.elapsedRealtime();
        WorkspaceScriptResult result = interrupt
            ? runUntilInterrupted(registry, new File(workspace, "output-written"))
            : registry.run("worker_job", new JSONObject());
        require(expectedStatus.equals(result.getStatus()), workspace.getName() + ": expected status " + expectedStatus
            + ", got " + result.getStatus());
        require(Objects.equals(expectedExit, result.getExitCode()), workspace.getName() + ": expected exit " + expectedExit
            + ", got " + result.getExitCode());
        if (interrupt) require("interrupted".equals(result.getErrorType()), "script did not report interruption");
        require("worker-out\nout\n".equals(result.getStdout()), workspace.getName() + ": stdout is incomplete");
        require("worker-err\nerr\n".equals(result.getStderr()), workspace.getName() + ": stderr is incomplete");
        require(new File(workspace, "worker-ready").isFile(), "background process did not start");
        require(SystemClock.elapsedRealtime() - start < 15_000, "child could expire before the stop check");

        Files.createFile(new File(workspace, "release-worker").toPath());
        File continued = new File(workspace, "worker-continued");
        long deadline = SystemClock.elapsedRealtime() + 1_000;
        do {
            require(!continued.exists(), "background process continued after the script returned");
            SystemClock.sleep(25);
        } while (SystemClock.elapsedRealtime() < deadline);
        require(!continued.exists(), "background process continued after the script returned");
    }

    private static WorkspaceScriptResult runUntilInterrupted(WorkspaceScriptRegistry registry, File outputWritten)
        throws Exception {
        AtomicBoolean interruptionRestored = new AtomicBoolean();
        FutureTask<WorkspaceScriptResult> run = new FutureTask<>(() -> {
            WorkspaceScriptResult result = registry.run("worker_job", new JSONObject());
            interruptionRestored.set(Thread.currentThread().isInterrupted());
            return result;
        });
        Thread runner = new Thread(run, "workspace-script-acceptance");
        runner.setDaemon(true);
        runner.start();
        try {
            long deadline = SystemClock.elapsedRealtime() + 5_000;
            while (!outputWritten.isFile() && runner.isAlive() && SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(10);
            }
            require(outputWritten.isFile() && runner.isAlive(), "script did not wait after writing its output");
        } finally {
            runner.interrupt();
            runner.join(5_000);
        }
        require(!runner.isAlive(), "interrupted script runner did not return");
        WorkspaceScriptResult result = run.get();
        require(interruptionRestored.get(), "script runner did not restore its interrupt flag");
        return result;
    }

    private static void deleteRecursively(File file) {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteRecursively(child);
        file.delete();
    }

    /** Use the shipped empty catalog with non-enabled/default local configuration. */
    private void noTrustedFixture() throws Exception {
        try (BufferedReader catalog = new BufferedReader(new InputStreamReader(
            getTargetContext().getAssets().open("runtime/trusted-extensions.tsv"), StandardCharsets.US_ASCII))) {
            String line;
            while ((line = catalog.readLine()) != null) {
                require(!line.startsWith("CLI\t"), "closed scenario requires a fixture-free CLI catalog");
            }
        }
        try (Binding bound = bind()) {
            Results results = new Results();
            Bundle refused = bound.worker.connect(VERSION, VERSION, results);
            require(!hasLease(refused), "fixture-free worker granted a lease");
            require(unreadable(bound.worker, refused), "a denied lease exposed a snapshot");
            bound.worker.request(refused, 1, requestId(refused, 1), deadline(), "new",
                title("must-not-create"), null);
            require(results.results.poll(400, TimeUnit.MILLISECONDS) == null,
                "a denied lease received a command result");
        }
    }

    /** Only requires a legitimate approved CLI fixture; sends no model or privileged commands. */
    private void authenticatedLifecycle() throws Exception {
        SharedPreferences prefs = ownerPreferences();
        assertConfigured(prefs);
        String marker = "r4-binder-" + UUID.randomUUID();
        String created = null;
        String generation;
        Bundle retired;
        String originalActive = null;

        try {
            try (Binding bound = bind()) {
                Results original = new Results();
                require(!hasLease(bound.worker.connect(VERSION + 1, VERSION + 1, original)),
                    "incompatible Binder protocol was accepted");
                Bundle lease = accept(bound.worker, original);
                generation = lease.getString("generation");
                originalActive = snapshot(bound.worker, lease).active;

                Bundle timed = request(bound.worker, original, lease, 1, SystemClock.elapsedRealtime() - 1,
                    "new", title(marker + "-expired"));
                require(timed.getBoolean("timedOut"), "expired command was not refused with timeout");
                Bundle accepted = request(bound.worker, original, lease, 2, deadline(), "new", title(marker));
                require(accepted.getBoolean("ok"), "authorized create did not execute");
                created = accepted.getString("created");
                require(created != null, "create did not return a session identity");

                Bundle duplicate = request(bound.worker, original, lease, 2, deadline(), "new",
                    title(marker + "-duplicate"));
                require(duplicate.getBoolean("ok") && created.equals(duplicate.getString("created")),
                    "repeated sequence did not return the original receipt");
                requireExactMarker(snapshot(bound.worker, lease), marker, created);

                bound.worker.disconnect(lease);
                waitFor(() -> unreadable(bound.worker, lease), REPLY_MS,
                    "disconnected Binder capability remained readable");
                require(!hasLease(bound.worker.renew(lease)), "disconnected lease was renewed");

                Results next = new Results();
                Bundle replacement = accept(bound.worker, next);
                require(generation.equals(replacement.getString("generation")),
                    "same Worker unexpectedly changed generation during reconnect");
                require(!lease.getString("token").equals(replacement.getString("token")),
                    "reconnect reused the disconnected capability");
                bound.worker.request(lease, 3, requestId(lease, 3), deadline(), "new",
                    title(marker + "-old-token"), null);
                require(request(bound.worker, next, replacement, 1, deadline(), "switch", session(created))
                    .getBoolean("ok"), "fresh token could not select marker session");
                requireExactMarker(snapshot(bound.worker, replacement), marker, created);
                retired = replacement;
            }

            // Service recreation must load the durable selected session, not replay old commands.
            String restoredId = created;
            waitFor(() -> diskHasActive(restoredId), REPLY_MS, "selected marker did not reach durable storage");
            try (ReadyWorker restarted = bindFreshGeneration(generation)) {
                Results results = restarted.results;
                Bundle lease = restarted.lease;
                require(!generation.equals(lease.getString("generation")),
                    "final unbind did not recreate a Worker generation");
                require(unreadable(restarted.worker, retired), "old Worker generation still readable");
                require(!hasLease(restarted.worker.renew(retired)), "old Worker generation could renew");
                restarted.worker.request(retired, 2, requestId(retired, 2), deadline(), "new",
                    title(marker + "-old-worker"), null);
                Snapshot restored = snapshot(restarted.worker, lease);
                require(created.equals(restored.active), "Worker did not restore the selected durable session");
                require(request(restarted.worker, results, lease, 1, deadline(), "switch", session(created))
                    .getBoolean("ok"), "fresh generation could not execute an authorized command");
                requireExactMarker(snapshot(restarted.worker, lease), marker, created);

                // Change persisted owner settings. Do not call revokeIfDisabled: exercise the real ContentObserver.
                require(prefs.edit().putString(MODE, "STANDARD").commit(), "could not save local revocation");
                waitFor(() -> unreadable(restarted.worker, lease), REPLY_MS,
                    "Worker did not observe local revocation");
                require(!hasLease(restarted.worker.connect(VERSION, VERSION, new Results())),
                    "revoked Worker admitted a replaced lease");
                restarted.worker.request(lease, 1, requestId(lease, 1), deadline(), "new",
                    title(marker + "-revoked"), null);
            }
            require(prefs.edit().putString(MODE, "DETACHED").commit(), "could not restore local test opt-in");
            try (Binding afterRevocation = bind()) {
                Results results = new Results();
                Bundle lease = accept(afterRevocation.worker, results);
                requireExactMarker(snapshot(afterRevocation.worker, lease), marker, created);
                if (originalActive != null) {
                    require(request(afterRevocation.worker, results, lease, 1, deadline(), "switch",
                        session(originalActive)).getBoolean("ok"), "could not restore initial session selection");
                }
                require(request(afterRevocation.worker, results, lease, 2, deadline(), "delete",
                    session(created)).getBoolean("ok"), "could not clean up marker");
                require(!snapshot(afterRevocation.worker, lease).ids.contains(created),
                    "test marker remained after cleanup");
            }
        } finally {
            // No privileged permissions or extension settings are enabled automatically.
            if (!"DETACHED".equals(prefs.getString(MODE, ""))) prefs.edit().putString(MODE, "DETACHED").commit();
        }
    }

    /** Opt-in on a fresh local test installation only. Uses no commands or model supplier. */
    private String binding100() throws Exception {
        assertConfigured(ownerPreferences());
        File files = getTargetContext().getFilesDir();
        require(!new File(files, "sessions.txt").exists() && !new File(files, "sessions.txt.bak").exists() &&
            !new File(files, "sessions.txt.recovery-original").exists(),
            "binding100 requires a fresh fixture-only install without existing history");
        final int initialFd = callerFdCount();
        final int initialDeath = Debug.getBinderDeathObjectCount();
        int peakFd = initialFd;
        int valid = 0;
        int disconnected = 0;
        int protocolRefusals = 0;
        // Keep a single Android binding open so teardown does not hide resource
        // growth by killing and restarting the Worker between iterations.
        try (Binding anchor = bind()) {
            for (int i = 0; i < 100; i++) {
                try (Binding trial = bind()) {
                    require(anchor.worker.asBinder().pingBinder(), "Worker exited during resource fixture");
                    if (i % 4 == 0) {
                        require(!hasLease(trial.worker.connect(VERSION + 1, VERSION + 1, new Results())),
                            "incompatible protocol unexpectedly opened a lease");
                        protocolRefusals++;
                    }
                    Results listener = new Results();
                    Bundle lease = accept(trial.worker, listener);
                    valid++;
                    IBinder.DeathRecipient watch = () -> { };
                    trial.worker.asBinder().linkToDeath(watch, 0);
                    try {
                        ParcelFileDescriptor fd = trial.worker.snapshot(lease);
                        require(fd != null, "could not open an authorized snapshot descriptor");
                        try (ParcelFileDescriptor ignored = fd) {
                            peakFd = Math.max(peakFd, callerFdCount());
                        }
                    } finally {
                        require(trial.worker.asBinder().unlinkToDeath(watch, 0),
                            "caller cleanup did not unlink the Worker death recipient");
                        trial.worker.disconnect(lease);
                    }
                    require(unreadable(trial.worker, lease), "retired listener capability still accepted");
                    disconnected++;
                }
            }
        }
        require(valid == 100 && disconnected == 100 && protocolRefusals == 25,
            "resource scenario did not cover all planned cycles");
        // Android's counters here are the instrumentation process, not the
        // remote Worker. Never infer remote FD or Job counts from these numbers.
        return "bound=" + valid + " disconnected=" + disconnected + " incompatible=" + protocolRefusals +
            " callerFdBefore=" + initialFd + " callerFdPeak=" + peakFd + " callerFdAfter=" + callerFdCount() +
            " callerBinderDeathBefore=" + initialDeath + " callerBinderDeathAfter=" + Debug.getBinderDeathObjectCount();
    }

    private int callerFdCount() {
        String[] descriptors = new File("/proc/self/fd").list();
        return descriptors == null ? -1 : descriptors.length;
    }

    /** Optional ten-minute monotonic deadline test; the fixture must keep a task active. */
    private void realLeaseExpiry() throws Exception {
        assertConfigured(ownerPreferences());
        try (Binding bound = bind()) {
            Results original = new Results();
            Bundle old = accept(bound.worker, original);
            long expires = old.getLong("expiresAt");
            require(expires - SystemClock.elapsedRealtime() > 8 * 60_000L,
                "unexpected lease TTL: cannot validate real expiry");
            require(snapshot(bound.worker, old).hasLiveTask,
                "realLeaseExpiry requires an approved long-lived local-fixture task already active");
            // An idle restart is not TTL evidence. A fresh lease in the same generation after the deadline proves it.
            while (SystemClock.elapsedRealtime() < expires + 30) {
                require(bound.worker.asBinder().pingBinder(), "Worker exited before the TTL test completed");
                SystemClock.sleep(Math.min(1_000, Math.max(1, expires + 30 - SystemClock.elapsedRealtime())));
            }
            require(unreadable(bound.worker, old), "expired lease still exposed a snapshot");
            require(!hasLease(bound.worker.renew(old)), "expired lease renewed after its real deadline");
            Bundle fresh = accept(bound.worker, new Results());
            require(old.getString("generation").equals(fresh.getString("generation")),
                "Worker generation changed: expiration not proven");
            snapshot(bound.worker, fresh);
        }
    }

    private void assertConfigured(SharedPreferences prefs) {
        require("DETACHED".equals(prefs.getString(MODE, "")) &&
            prefs.getBoolean(CLI, false) && !"OFF".equals(prefs.getString(ROOT, "OFF")),
            "requires local DETACHED opt-in, enabled verified CLI, and a permitted root-channel setting");
    }

    private SharedPreferences ownerPreferences() {
        return getTargetContext().getSharedPreferences("agent_prefs", Context.MODE_PRIVATE);
    }

    private static boolean hasLease(Bundle lease) {
        return lease != null && lease.getString("token") != null && !lease.getString("token").isEmpty();
    }

    private static Bundle accept(IRuntimeWorker worker, Results results) throws Exception {
        long until = SystemClock.elapsedRealtime() + REPLY_MS;
        do {
            Bundle lease = worker.connect(VERSION, VERSION, results);
            if (hasLease(lease)) {
                require(lease.getInt("version") == VERSION && lease.getString("generation") != null,
                    "Worker did not return negotiated protocol metadata");
                return lease;
            }
            SystemClock.sleep(100);
        } while (SystemClock.elapsedRealtime() < until);
        throw new AssertionError("production Worker refused the lease; verify trusted CLI and owner settings");
    }

    private static long deadline() { return SystemClock.elapsedRealtime() + 5_000; }

    private static Bundle title(String text) {
        Bundle arg = new Bundle();
        arg.putString("title", text);
        return arg;
    }

    private static Bundle session(String id) {
        Bundle arg = new Bundle();
        arg.putString("session", id);
        return arg;
    }

    private static Bundle request(IRuntimeWorker worker, Results results, Bundle lease, long seq, long expires,
                                  String operation, Bundle input) throws Exception {
        worker.request(lease, seq, requestId(lease, seq), expires, operation, input, null);
        Reply reply = results.results.poll(REPLY_MS, TimeUnit.MILLISECONDS);
        require(reply != null, "timed out waiting for a real Binder callback");
        require(seq == reply.sequence && lease.getString("token").equals(reply.token),
            "received a result for another Binder command");
        return reply.bundle;
    }

    private static String requestId(Bundle lease, long sequence) {
        String token = lease.getString("token");
        return "android11-" + (token == null ? "unleased" : token) + "-" + sequence;
    }

    private static boolean unreadable(IRuntimeWorker worker, Bundle lease) throws Exception {
        try (ParcelFileDescriptor descriptor = worker.snapshot(lease)) {
            return descriptor == null;
        }
    }

    private static Snapshot snapshot(IRuntimeWorker worker, Bundle lease) throws Exception {
        ParcelFileDescriptor descriptor = worker.snapshot(lease);
        require(descriptor != null, "Worker snapshot unavailable to authorized Binder peer");
        try (ParcelFileDescriptor.AutoCloseInputStream input = new ParcelFileDescriptor.AutoCloseInputStream(descriptor)) {
            require(descriptor.getStatSize() >= 0 && descriptor.getStatSize() <= MAX_SNAPSHOT,
                "Worker sent an invalid snapshot length");
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) != -1) {
                require(count > 0 && output.size() <= MAX_SNAPSHOT - count, "oversized snapshot");
                output.write(buffer, 0, count);
            }
            JSONObject wire = new JSONObject(new String(output.toByteArray(), StandardCharsets.UTF_8));
            SessionSnapshot persisted = SessionCodec.INSTANCE.decode(wire.getString("sessions"));
            require(persisted != null, "Worker sent an invalid session snapshot");
            JSONObject tasks = wire.getJSONObject("tasks");
            boolean active = false;
            var keys = tasks.keys();
            while (keys.hasNext()) {
                JSONObject task = tasks.getJSONObject(keys.next());
                active |= task.optBoolean("run") || task.has("approval");
            }
            return new Snapshot(persisted, active);
        }
    }

    private boolean diskHasActive(String id) {
        SessionSnapshot durable = new SessionStore(new File(getTargetContext().getFilesDir(), "sessions.txt")).load();
        return durable != null && id.equals(durable.getActiveSessionId());
    }

    private static void requireExactMarker(Snapshot value, String marker, String id) {
        int count = 0;
        for (ChatSession session : value.sessions.getSessions()) {
            if (session.getTitle().startsWith(marker)) {
                require(session.getTitle().equals(marker) && session.getId().equals(id),
                    "an expired, disconnected, revoked, or replayed create changed sessions");
                count++;
            }
        }
        require(count == 1, "accepted marker not uniquely present");
    }

    @FunctionalInterface private interface Condition { boolean met() throws Exception; }

    private static void waitFor(Condition condition, long timeout, String message) throws Exception {
        long until = SystemClock.elapsedRealtime() + timeout;
        do {
            if (condition.met()) return;
            SystemClock.sleep(25);
        } while (SystemClock.elapsedRealtime() < until);
        throw new AssertionError(message);
    }

    private ReadyWorker bindFreshGeneration(String previous) throws Exception {
        long until = SystemClock.elapsedRealtime() + REPLY_MS;
        do {
            Binding trial = bind();
            boolean accepted = false;
            try {
                Results results = new Results();
                Bundle lease = trial.worker.connect(VERSION, VERSION, results);
                if (hasLease(lease)) {
                    if (!previous.equals(lease.getString("generation"))) {
                        accepted = true;
                        return new ReadyWorker(trial, results, lease);
                    }
                    trial.worker.disconnect(lease);
                }
            } catch (DeadObjectException expectedDuringRestart) {
                // A stale proxy is the normal transient state during service recreation.
            } finally {
                if (!accepted) trial.close();
            }
            SystemClock.sleep(150);
        } while (SystemClock.elapsedRealtime() < until);
        throw new AssertionError("final unbind did not produce a fresh Worker generation");
    }

    private Binding bind() throws Exception {
        Binding binding = new Binding(getTargetContext());
        try {
            require(binding.context.bindService(new Intent().setComponent(new ComponentName(
                binding.context.getPackageName(), SERVICE)), binding.connection, Context.BIND_AUTO_CREATE),
                "Android rejected service binding");
            binding.registered = true;
            require(binding.ready.await(REPLY_MS, TimeUnit.MILLISECONDS) && binding.worker != null,
                "Android did not connect the Worker service");
            require(binding.worker.asBinder().queryLocalInterface(DESCRIPTOR) == null,
                "service returned a local Stub instead of a cross-process Binder proxy");
            return binding;
        } catch (Exception | AssertionError error) {
            binding.close();
            throw error;
        }
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    private static final class ReadyWorker implements AutoCloseable {
        final Binding binding;
        final IRuntimeWorker worker;
        final Results results;
        final Bundle lease;

        ReadyWorker(Binding binding, Results results, Bundle lease) {
            this.binding = binding;
            this.worker = binding.worker;
            this.results = results;
            this.lease = lease;
        }

        @Override public void close() { binding.close(); }
    }

    private static final class Binding implements AutoCloseable {
        final Context context;
        final CountDownLatch ready = new CountDownLatch(1);
        volatile IRuntimeWorker worker;
        boolean registered;
        final ServiceConnection connection = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder service) {
                worker = IRuntimeWorker.Stub.asInterface(service);
                ready.countDown();
            }
            @Override public void onServiceDisconnected(ComponentName name) {
                // Keep the initial proxy for capability checks until the scenario closes.
                ready.countDown();
            }
            @Override public void onNullBinding(ComponentName name) { ready.countDown(); }
        };

        Binding(Context context) { this.context = context; }

        @Override public void close() {
            if (registered) {
                registered = false;
                context.unbindService(connection);
            }
        }
    }

    private static final class Results extends IRuntimeEvents.Stub {
        final LinkedBlockingQueue<Reply> results = new LinkedBlockingQueue<>(16);
        @Override public void onStateChanged(String generation) { }
        @Override public void onCommandResult(String token, long sequence, Bundle value) {
            results.offer(new Reply(token, sequence, value));
        }
    }

    private static final class Reply {
        final String token;
        final long sequence;
        final Bundle bundle;
        Reply(String token, long sequence, Bundle bundle) {
            this.token = token;
            this.sequence = sequence;
            this.bundle = bundle;
        }
    }

    private static final class Snapshot {
        final SessionSnapshot sessions;
        final String active;
        final Set<String> ids = new HashSet<>();
        final boolean hasLiveTask;

        Snapshot(SessionSnapshot sessions, boolean hasLiveTask) {
            this.sessions = sessions;
            this.active = sessions.getActiveSessionId();
            this.hasLiveTask = hasLiveTask;
            for (ChatSession session : sessions.getSessions()) ids.add(session.getId());
        }
    }
}
