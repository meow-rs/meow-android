package io.github.madeye.meow.aidl;
import io.github.madeye.meow.aidl.TrafficStats;

interface IMeowServiceCallback {
    void stateChanged(int state, String profileName, String msg);
    void trafficUpdated(long profileId, in TrafficStats stats);
    void trafficPersisted(long profileId);
    oneway void wifiModeChanged(String state);
}
