package org.streamagent.domain.access;

/** Native adapters share the platform maintenance timer and durable schedule leases. */
public interface ApplicationScheduleExecutor { void executeReady(); }
