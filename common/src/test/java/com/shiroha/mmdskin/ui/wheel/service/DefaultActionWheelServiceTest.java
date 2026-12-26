package com.shiroha.mmdskin.ui.wheel.service;

import com.shiroha.mmdskin.ui.config.ActionWheelConfig;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DefaultActionWheelServiceTest {
    @Test
    void shouldMapConfiguredActionsAndAppendStopOption() {
        ActionWheelConfig.ActionEntry wave = new ActionWheelConfig.ActionEntry();
        wave.name = "Wave";
        wave.animId = "wave";
        ActionWheelConfig.ActionEntry bow = new ActionWheelConfig.ActionEntry();
        bow.name = "Bow";
        bow.animId = "bow";

        DefaultActionWheelService service = new DefaultActionWheelService(
                () -> List.of(wave, bow),
                new FakeActionRuntimePort(true, true),
                new RecordingActionSyncPort(),
                () -> "Stop Action");

        List<ActionOption> options = service.loadActions();

        assertEquals(List.of(
                new ActionOption("Wave", "wave"),
                new ActionOption("Bow", "bow"),
                new ActionOption("Stop Action", DefaultActionWheelService.STOP_ACTION_ID)), options);
    }

    @Test
    void shouldFallbackStopLabelWithoutRawTranslationKey() {
        DefaultActionWheelService service = new DefaultActionWheelService(
                List::of,
                new FakeActionRuntimePort(true, true),
                new RecordingActionSyncPort());

        ActionOption stopOption = service.loadActions().getLast();

        assertEquals(DefaultActionWheelService.STOP_ACTION_ID, stopOption.animId());
        assertEquals(DefaultActionWheelService.STOP_ACTION_FALLBACK, stopOption.displayName());
    }

    @Test
    void shouldSyncOnlyWhenLocalActionSucceeds() {
        AtomicReference<String> syncedAnimId = new AtomicReference<>();
        AtomicInteger stopCalls = new AtomicInteger();
        DefaultActionWheelService service = new DefaultActionWheelService(
                List::of,
                new FakeActionRuntimePort(false, false),
                new RecordingActionSyncPort(syncedAnimId, stopCalls),
                () -> "Stop");

        service.selectAction("wave");

        assertNull(syncedAnimId.get());

        DefaultActionWheelService successfulService = new DefaultActionWheelService(
                List::of,
                new FakeActionRuntimePort(true, true),
                new RecordingActionSyncPort(syncedAnimId, stopCalls),
                () -> "Stop");

        successfulService.selectAction("bow");

        assertEquals("bow", syncedAnimId.get());
        assertEquals(0, stopCalls.get());
    }

    @Test
    void shouldStopLocalActionAndSyncAnimStopOnlyWhenStopSucceeds() {
        AtomicReference<String> syncedAnimId = new AtomicReference<>();
        AtomicInteger stopCalls = new AtomicInteger();
        AtomicBoolean playCalled = new AtomicBoolean();
        AtomicBoolean stopCalled = new AtomicBoolean();

        DefaultActionWheelService failingService = new DefaultActionWheelService(
                List::of,
                new DefaultActionWheelService.ActionRuntimePort() {
                    @Override
                    public boolean playLocalAction(String animId) {
                        playCalled.set(true);
                        return true;
                    }

                    @Override
                    public boolean stopLocalAction() {
                        stopCalled.set(true);
                        return false;
                    }
                },
                new RecordingActionSyncPort(syncedAnimId, stopCalls),
                () -> "Stop");

        failingService.selectAction(DefaultActionWheelService.STOP_ACTION_ID);

        assertFalse(playCalled.get());
        assertTrue(stopCalled.get());
        assertNull(syncedAnimId.get());
        assertEquals(0, stopCalls.get());

        DefaultActionWheelService successfulService = new DefaultActionWheelService(
                List::of,
                new FakeActionRuntimePort(false, true),
                new RecordingActionSyncPort(syncedAnimId, stopCalls),
                () -> "Stop");

        successfulService.selectAction(DefaultActionWheelService.STOP_ACTION_ID);

        assertNull(syncedAnimId.get());
        assertEquals(1, stopCalls.get());
    }

    private record FakeActionRuntimePort(boolean playResult, boolean stopResult)
            implements DefaultActionWheelService.ActionRuntimePort {
        @Override
        public boolean playLocalAction(String animId) {
            return playResult;
        }

        @Override
        public boolean stopLocalAction() {
            return stopResult;
        }
    }

    private record RecordingActionSyncPort(AtomicReference<String> syncedAnimId, AtomicInteger stopCalls)
            implements ActionSyncPort {
        private RecordingActionSyncPort() {
            this(new AtomicReference<>(), new AtomicInteger());
        }

        @Override
        public void syncAction(String animId) {
            syncedAnimId.set(animId);
        }

        @Override
        public void syncAnimStop() {
            stopCalls.incrementAndGet();
        }
    }
}
