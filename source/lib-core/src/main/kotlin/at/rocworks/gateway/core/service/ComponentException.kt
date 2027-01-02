package at.rocworks.gateway.core.service

/** Why a component can't be created, changed, started or stopped, or why another operation of the configuration API failed. The message has no secrets and is made for the user. */
class ComponentException(val error: Error, override val message: String) : Exception(message) {
    enum class Error(val code: Int) {
        NotFound(1),
        AlreadyExists(2),
        NotSupported(3),
        InvalidConfig(4),
        StartFailed(5),
        StopFailed(6),
        GatewayStopping(7),
        LoginFailed(8),
        TooManyLogins(9),
        SaveFailed(10),
        Internal(11),
        NotAllowed(12)
    }
}
