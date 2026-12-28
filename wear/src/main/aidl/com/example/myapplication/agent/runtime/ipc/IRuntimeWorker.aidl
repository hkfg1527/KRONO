package com.example.myapplication.agent.runtime.ipc;

import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import com.example.myapplication.agent.runtime.ipc.IRuntimeEvents;

interface IRuntimeWorker {
    Bundle connect(int minVersion, int maxVersion, IRuntimeEvents events);
    Bundle renew(in Bundle lease);
    oneway void revokeIfDisabled();
    oneway void disconnect(in Bundle lease);
    ParcelFileDescriptor snapshot(in Bundle lease);
    /** Read the durable receipt for a previously timed-out request; never executes it. */
    Bundle queryReceipt(in Bundle lease, long sequence, String requestId);
    oneway void request(in Bundle lease, long sequence, String requestId, long expiresAtMs, String operation, in Bundle arguments,
        in @nullable ParcelFileDescriptor payload);
}
