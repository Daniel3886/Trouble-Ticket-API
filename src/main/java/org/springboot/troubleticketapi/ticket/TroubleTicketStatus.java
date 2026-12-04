package org.springboot.troubleticketapi.ticket;

import com.fasterxml.jackson.annotation.JsonProperty;

enum TroubleTicketStatus {
    @JsonProperty("new")
    NEW,
    @JsonProperty("acknowledged")
    ACKNOWLEDGED,
    @JsonProperty("inProgress")
    IN_PROGRESS,
    @JsonProperty("resolved")
    RESOLVED,
    @JsonProperty("closed")
    CLOSED,
    @JsonProperty("rejected")
    REJECTED
}
