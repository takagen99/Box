package com.github.tvbox.osc.server;

import com.github.tvbox.osc.util.HawkConfig;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ConfigTransferTest {

    @Test
    public void testValidConfigPasses() {
        String json = "{"
                + "\"app\":\"yingshicang2026\","
                + "\"version\":1,"
                + "\"sources\":{"
                + "  \"api_url\":\"https://example.com/tv.json\","
                + "  \"api_history\":[\"https://example.com/tv.json\"],"
                + "  \"live_url\":\"https://example.com/live.txt\""
                + "},"
                + "\"settings\":{"
                + "  \"play_type\":2,"
                + "  \"play_render\":1,"
                + "  \"doh_url\":2,"
                + "  \"play_buffer_threads\":4,"
                + "  \"video_purify\":true,"
                + "  \"ijk_codec\":\"硬解码\""
                + "}"
                + "}";

        ConfigTransfer.ValidationResult res = ConfigTransfer.validateAndParse(json);
        assertTrue(res.valid);
        assertTrue(res.errors.isEmpty());
        assertEquals("https://example.com/tv.json", res.valuesToWrite.get(HawkConfig.API_URL));
        assertEquals(2, res.valuesToWrite.get(HawkConfig.DOH_URL));
        assertEquals(4, res.valuesToWrite.get(HawkConfig.PLAY_BUFFER_THREADS));
        assertEquals(true, res.valuesToWrite.get(HawkConfig.VIDEO_PURIFY));
        assertEquals(1, ((List<?>) res.valuesToWrite.get(HawkConfig.API_HISTORY)).size());
    }

    @Test
    public void testInvalidSchemaAndOutOfRangeRejected() {
        String badJson = "{"
                + "\"app\":\"other\","
                + "\"version\":2,"
                + "\"sources\":{\"unknown_key\":\"x\"},"
                + "\"settings\":{"
                + "  \"doh_url\":6,"
                + "  \"play_buffer_threads\":3,"
                + "  \"video_purify\":\"yes\""
                + "}"
                + "}";

        ConfigTransfer.ValidationResult res = ConfigTransfer.validateAndParse(badJson);
        assertFalse(res.valid);
        assertTrue(res.errors.size() >= 5);
    }

    @Test
    public void testMalformedJsonRejected() {
        ConfigTransfer.ValidationResult res = ConfigTransfer.validateAndParse("{not-json");
        assertFalse(res.valid);
        assertFalse(res.errors.isEmpty());
    }
}
