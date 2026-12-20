package com.example.myapplication.agent.runtime.ipc;

import android.os.Bundle;

oneway interface IRuntimeEvents {
    void onStateChanged(String generation);
    void onCommandResult(String token, long sequence, in Bundle result);
}
