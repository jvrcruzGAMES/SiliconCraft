package games.jvrcruz.siliconcraft.blockentity;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

public class ViewerReconciliationTest {

    private static final class FakePlayer {
        final String name;
        boolean connected = true;
        boolean computerMenuOpen = false;

        FakePlayer(String name) {
            this.name = name;
        }
    }

    @Test
    void createMenuBeforeContainerMenuAssignmentIsNotEvictedAndRestoresOpenViewers() {
        CopyOnWriteArrayList<FakePlayer> activeViewers = new CopyOnWriteArrayList<>();
        List<FakePlayer> worldPlayers = new ArrayList<>();
        List<FakePlayer> removedCallbacks = new ArrayList<>();

        FakePlayer staleViewer = new FakePlayer("stale");
        activeViewers.add(staleViewer); // closed earlier

        FakePlayer openingPlayer = new FakePlayer("player1");
        worldPlayers.add(staleViewer);
        worldPlayers.add(openingPlayer);

        // Simulate createMenu ordering: refresh BEFORE adding openingPlayer (whose containerMenu is not set yet)
        boolean addedDuringCreate = ComputerBlockEntity.reconcileViewers(
                activeViewers,
                worldPlayers,
                p -> p.connected && p.computerMenuOpen,
                removedCallbacks::add
        );
        assertFalse(addedDuringCreate);
        assertEquals(List.of(staleViewer), removedCallbacks);
        activeViewers.addIfAbsent(openingPlayer);
        assertEquals(List.of(openingPlayer), activeViewers);

        // ServerPlayer.openMenu assigns containerMenu right after createMenu returns
        openingPlayer.computerMenuOpen = true;

        // Subsequent server ticks must retain openingPlayer
        boolean addedOnTick = ComputerBlockEntity.reconcileViewers(
                activeViewers,
                worldPlayers,
                p -> p.connected && p.computerMenuOpen,
                removedCallbacks::add
        );
        assertFalse(addedOnTick);
        assertEquals(List.of(openingPlayer), activeViewers);

        // If activeViewers missed an open player, world scan restores them
        FakePlayer secondViewer = new FakePlayer("player2");
        secondViewer.computerMenuOpen = true;
        worldPlayers.add(secondViewer);
        boolean restored = ComputerBlockEntity.reconcileViewers(
                activeViewers,
                worldPlayers,
                p -> p.connected && p.computerMenuOpen,
                removedCallbacks::add
        );
        assertTrue(restored);
        assertEquals(List.of(openingPlayer, secondViewer), activeViewers);

        // Disconnecting / closing removes viewer and triggers callback
        openingPlayer.connected = false;
        secondViewer.computerMenuOpen = false;
        ComputerBlockEntity.reconcileViewers(
                activeViewers,
                worldPlayers,
                p -> p.connected && p.computerMenuOpen,
                removedCallbacks::add
        );
        assertTrue(activeViewers.isEmpty());
        assertEquals(List.of(staleViewer, openingPlayer, secondViewer), removedCallbacks);
    }
}
