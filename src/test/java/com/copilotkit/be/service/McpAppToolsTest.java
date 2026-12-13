package com.copilotkit.be.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class McpAppToolsTest {
    @Test
    void preservesNumericSchemaBoundsWithTheApplicationMapper() throws Exception {
        var mapper = new ObjectMapper().registerModule(
                new SimpleModule().addSerializer(Long.class, ToStringSerializer.instance));
        long maximum = 9_007_199_254_740_991L;
        var schema = Map.of("properties", Map.of("orders", Map.of("maximum", maximum)));

        assertTrue(mapper.valueToTree(schema).at("/properties/orders/maximum").isTextual());
        var bound = McpAppTools.toJsonObject(mapper, schema).at("/properties/orders/maximum");
        assertTrue(bound.isIntegralNumber());
        assertEquals(maximum, bound.longValue());
    }
}
