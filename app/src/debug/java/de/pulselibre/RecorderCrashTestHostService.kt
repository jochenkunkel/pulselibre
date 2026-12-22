package de.pulselibre

/**
 * Debug-only process wrapper for the real recorder service. It runs in the isolated crash-test process so API tests
 * can SIGKILL the recorder together with its in-flight writer and queued writes without killing instrumentation.
 */
class RecorderCrashTestHostService : CirqaContinuousRecordingService()
