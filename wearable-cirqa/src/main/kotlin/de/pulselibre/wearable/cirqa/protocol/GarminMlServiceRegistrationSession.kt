package de.pulselibre.wearable.cirqa.protocol

/**
 * Pure decision state for registering an ordered set of Garmin ML services.
 * It selects the next service and defines whether a rejected service stops the sequence;
 * callers own transport writes, logging, and service-specific side effects.
 */
class GarminMlServiceRegistrationSession(
    serviceIds: List<Int>,
    private val continueAfterRejectedService: Boolean,
) {
    enum class State { IDLE, WAITING_FOR_RESPONSE, COMPLETE, FAILED }

    data class Transition(
        val response: GarminMlOffline.RegisterResponse,
        val nextServiceId: Int?,
        val stoppedByRejection: Boolean,
    )

    private val services = serviceIds.toList()
    private var serviceIndex = -1

    var state: State = State.IDLE
        private set

    var pendingServiceId: Int = 0
        private set

    init {
        require(services.isNotEmpty()) { "At least one ML service must be registered" }
        require(services.all { it in 1..32767 }) { "ML service IDs must be in 1..32767" }
        require(services.distinct().size == services.size) { "ML service IDs must be unique" }
    }

    fun begin(): Int {
        check(state == State.IDLE) { "Registration sequence already started" }
        serviceIndex = 0
        pendingServiceId = services[serviceIndex]
        state = State.WAITING_FOR_RESPONSE
        return pendingServiceId
    }

    /** Returns null for a malformed, unrelated, or out-of-sequence response. */
    fun accept(packet: ByteArray): Transition? {
        if (state != State.WAITING_FOR_RESPONSE) return null
        val response = GarminMlOffline.inspectRegisterResponse(packet) ?: return null
        if (response.serviceId != pendingServiceId) return null

        if (!response.accepted && !continueAfterRejectedService) {
            state = State.FAILED
            pendingServiceId = -1
            return Transition(response, nextServiceId = null, stoppedByRejection = true)
        }

        serviceIndex++
        val nextServiceId = services.getOrNull(serviceIndex)
        if (nextServiceId == null) {
            state = State.COMPLETE
            pendingServiceId = -1
        } else {
            pendingServiceId = nextServiceId
        }
        return Transition(response, nextServiceId, stoppedByRejection = false)
    }
}
