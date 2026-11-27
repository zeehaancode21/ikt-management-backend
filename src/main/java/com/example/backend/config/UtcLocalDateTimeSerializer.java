package com.example.backend.config;

import java.io.IOException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.SerializerProvider;

/**
 * Writes a LocalDateTime as an explicit UTC instant (e.g. "2026-11-12T07:23:00Z").
 *
 * A plain LocalDateTime has no zone, so a browser reads "2026-11-12T07:23:00" as ITS OWN local
 * time - a viewer in the US would see the server's clock number unchanged. With the trailing "Z"
 * the browser converts the moment into each viewer's own timezone.
 *
 * Used only on RFI fields (via @JsonSerialize), so other modules are not affected.
 */
public class UtcLocalDateTimeSerializer extends JsonSerializer<LocalDateTime> {

    @Override
    public void serialize(LocalDateTime value, JsonGenerator gen, SerializerProvider serializers) throws IOException {
        if (value == null) {
            gen.writeNull();
            return;
        }
        // The value was written with LocalDateTime.now() in the JVM zone (UTC - see BackendApplication).
        Instant instant = value.atZone(ZoneId.systemDefault()).toInstant();
        gen.writeString(instant.toString());
    }
}