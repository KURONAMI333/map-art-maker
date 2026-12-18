package com.kuronami.mapartmaker.client;

import com.kuronami.mapartmaker.network.MapArtFeedbackPayload;
import com.kuronami.mapartmaker.network.ModNetwork;

import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MapArtFeedbackHolderTest {

    @BeforeEach
    void resetBefore() {
        MapArtFeedbackHolder.clear();
        MapArtFeedbackHolder.clearPendingUrlFallback();
    }

    @AfterEach
    void resetAfter() {
        MapArtFeedbackHolder.clear();
        MapArtFeedbackHolder.clearPendingUrlFallback();
    }

    @Test
    void rateLimitedTranslatableTriggersPendingFallbackOnlyOnce() {
        AtomicInteger calls = new AtomicInteger();
        MapArtFeedbackHolder.setPendingUrlFallback(() -> {
            calls.incrementAndGet();
            return true;
        });
        Component rateLimited = Component.translatable(ModNetwork.RATE_LIMITED_KEY);

        MapArtFeedbackHolder.accept(new MapArtFeedbackPayload(false, rateLimited));

        assertEquals(1, calls.get());
        assertFalse(MapArtFeedbackHolder.success());
        assertTrue(MapArtFeedbackHolder.message().getString().isEmpty(),
                "fallback in progress should clear the error while the client fetch runs");

        // The fallback was consumed; a second 429 must fall through to the normal message and not loop.
        MapArtFeedbackHolder.accept(new MapArtFeedbackPayload(false, rateLimited));

        assertEquals(1, calls.get());
        assertFalse(MapArtFeedbackHolder.success());
        assertFalse(MapArtFeedbackHolder.message().getString().isEmpty());
    }

    @Test
    void legacyV100RateLimitedLiteralTriggersFallback() {
        AtomicInteger calls = new AtomicInteger();
        MapArtFeedbackHolder.setPendingUrlFallback(() -> {
            calls.incrementAndGet();
            return true;
        });

        MapArtFeedbackHolder.accept(new MapArtFeedbackPayload(false,
                Component.literal("the server answered 429")));

        assertEquals(1, calls.get());
        assertFalse(MapArtFeedbackHolder.success());
        assertTrue(MapArtFeedbackHolder.message().getString().isEmpty());
    }

    @Test
    void otherFailuresDoNotTriggerFallbackAndConsumeIt() {
        AtomicInteger calls = new AtomicInteger();
        MapArtFeedbackHolder.setPendingUrlFallback(() -> {
            calls.incrementAndGet();
            return true;
        });

        MapArtFeedbackHolder.accept(new MapArtFeedbackPayload(false,
                Component.literal("the server answered 404")));

        assertEquals(0, calls.get());
        assertFalse(MapArtFeedbackHolder.success());
        assertEquals("the server answered 404", MapArtFeedbackHolder.message().getString());

        // The pending fallback was still consumed by the first response.
        MapArtFeedbackHolder.accept(new MapArtFeedbackPayload(false,
                Component.literal("the server answered 429")));
        assertEquals(0, calls.get());
        assertEquals("the server answered 429", MapArtFeedbackHolder.message().getString());
    }

    @Test
    void successFeedbackDoesNotTriggerFallbackAndConsumesIt() {
        AtomicInteger calls = new AtomicInteger();
        MapArtFeedbackHolder.setPendingUrlFallback(() -> {
            calls.incrementAndGet();
            return true;
        });

        MapArtFeedbackHolder.accept(new MapArtFeedbackPayload(true,
                Component.literal("Created 1 map(s).")));

        assertEquals(0, calls.get());
        assertTrue(MapArtFeedbackHolder.success());
        assertEquals("Created 1 map(s).", MapArtFeedbackHolder.message().getString());

        MapArtFeedbackHolder.accept(new MapArtFeedbackPayload(false,
                Component.translatable(ModNetwork.RATE_LIMITED_KEY)));
        assertEquals(0, calls.get());
    }

    @Test
    void declinedFallbackKeepsRateLimitedMessage() {
        MapArtFeedbackHolder.setPendingUrlFallback(() -> false);
        Component rateLimited = Component.translatable(ModNetwork.RATE_LIMITED_KEY);

        MapArtFeedbackHolder.accept(new MapArtFeedbackPayload(false, rateLimited));

        assertFalse(MapArtFeedbackHolder.success());
        assertTrue(MapArtFeedbackHolder.message().getContents() instanceof TranslatableContents);
        TranslatableContents contents = (TranslatableContents) MapArtFeedbackHolder.message().getContents();
        assertEquals(ModNetwork.RATE_LIMITED_KEY, contents.getKey());
    }

    @Test
    void recognizesOnlyRateLimitedFeedback() {
        assertTrue(MapArtFeedbackHolder.isRateLimitedFeedback(
                Component.translatable(ModNetwork.RATE_LIMITED_KEY)));
        assertTrue(MapArtFeedbackHolder.isRateLimitedFeedback(
                Component.literal("the server answered 429")));
        assertFalse(MapArtFeedbackHolder.isRateLimitedFeedback(
                Component.literal("the server answered 503")));
        assertFalse(MapArtFeedbackHolder.isRateLimitedFeedback(
                Component.literal("Created 1 map(s).")));
    }
}
