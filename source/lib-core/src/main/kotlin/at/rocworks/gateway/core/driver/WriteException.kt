package at.rocworks.gateway.core.driver

/** Tells the client why a value was not written. The driver has logged it already. */
class WriteException(message: String) : Exception(message, null, false, false)
