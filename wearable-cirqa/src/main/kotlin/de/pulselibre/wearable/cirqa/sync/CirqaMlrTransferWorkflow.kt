package de.pulselibre.wearable.cirqa.sync

/** State machine for one FileAccess pull's MLR service/configure/data sequence. */
class CirqaMlrTransferWorkflow {
    enum class Phase { IDLE, AWAITING_REGISTRATION, CONFIGURING, TRANSFERRING, FAILED }

    enum class Failure { INVALID_TRANSFER_HANDLE, REGISTRATION_REJECTED, INVALID_ROUTING_HANDLE, CONFIGURATION_REJECTED }

    sealed class Decision {
        object Ignore : Decision()
        object RegisterService : Decision()
        data class Configure(val routingHandle: Int, val transferHandle: Long, val value: ByteArray) : Decision()
        data class Failed(val failure: Failure) : Decision()
        object Configured : Decision()
    }

    var phase: Phase = Phase.IDLE
        private set
    var routingHandle: Int? = null
        private set
    var transferHandle: Long? = null
        private set

    @Synchronized
    fun beginPull(transferHandle: Long): Decision {
        if (phase != Phase.IDLE) return Decision.Ignore
        if (transferHandle !in 1..MAX_TRANSFER_HANDLE) {
            phase = Phase.FAILED
            return Decision.Failed(Failure.INVALID_TRANSFER_HANDLE)
        }
        this.transferHandle = transferHandle
        phase = Phase.AWAITING_REGISTRATION
        return Decision.RegisterService
    }

    @Synchronized
    fun observeRegistration(accepted: Boolean, routingHandle: Int?): Decision {
        if (phase != Phase.AWAITING_REGISTRATION) return Decision.Ignore
        if (!accepted) return fail(Failure.REGISTRATION_REJECTED)
        if (routingHandle == null || routingHandle !in 1..MAX_ROUTING_HANDLE) {
            return fail(Failure.INVALID_ROUTING_HANDLE)
        }
        val transfer = transferHandle ?: return fail(Failure.INVALID_TRANSFER_HANDLE)
        this.routingHandle = routingHandle
        phase = Phase.CONFIGURING
        return Decision.Configure(routingHandle, transfer, configureValue(routingHandle, transfer))
    }

    @Synchronized
    fun observeConfigureResponse(success: Boolean): Decision {
        if (phase != Phase.CONFIGURING) return Decision.Ignore
        if (!success) return fail(Failure.CONFIGURATION_REJECTED)
        phase = Phase.TRANSFERRING
        return Decision.Configured
    }

    @Synchronized
    fun routesTransferData(handle: Int): Boolean = phase == Phase.TRANSFERRING && routingHandle == handle

    @Synchronized
    fun completeTransfer() {
        clear()
    }

    @Synchronized
    fun reset() {
        clear()
    }

    private fun configureValue(handle: Int, transfer: Long): ByteArray = byteArrayOf(
        handle.toByte(), 0, 0,
        transfer.toByte(), (transfer ushr 8).toByte(),
        (transfer ushr 16).toByte(), (transfer ushr 24).toByte(),
    )

    private fun fail(failure: Failure): Decision.Failed {
        phase = Phase.FAILED
        return Decision.Failed(failure)
    }

    private fun clear() {
        phase = Phase.IDLE
        routingHandle = null
        transferHandle = null
    }

    companion object {
        const val MAX_ROUTING_HANDLE = 127
        const val MAX_TRANSFER_HANDLE = 0xffff_ffffL
    }
}
