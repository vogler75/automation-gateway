package at.rocworks.gateway.core.data

import io.vertx.core.shareddata.Shareable

/** The last values of a topic in the answer of a driver. They are passed on as they are, because JSON can't contain all types. */
class LastValues(val values: List<DataPoint>) : Shareable

/** Values that a logger has missed, for the same reason not as JSON. */
class MissedValues(val values: List<DataPoint>) : Shareable
