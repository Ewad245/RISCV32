package cse311.gui;

import javafx.scene.layout.VBox;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GuiFixesTest {

    private static final class FakeJediTermContainer extends VBox {
    }

    private static final class FakeTerminalChild extends VBox {
    }

    @Test
    void testIsInputConsumerMatchesInputAncestorsOnly() {
        VBox regularPane = new VBox();
        VBox childInsideRegular = new VBox();
        regularPane.getChildren().add(childInsideRegular);

        FakeJediTermContainer terminalContainer = new FakeJediTermContainer();
        VBox nestedInsideTerminal = new VBox();
        terminalContainer.getChildren().add(nestedInsideTerminal);

        FakeTerminalChild terminalNode = new FakeTerminalChild();

        assertAll("inputConsumerChecks",
            () -> assertFalse(GuiApp.isInputConsumer(null), "Null node is not an input consumer"),
            () -> assertFalse(GuiApp.isInputConsumer(childInsideRegular), "Regular container is not an input consumer"),
            () -> assertTrue(GuiApp.isInputConsumer(nestedInsideTerminal), "Node nested inside JediTerm container must be an input consumer"),
            () -> assertTrue(GuiApp.isInputConsumer(terminalNode), "Terminal node must be an input consumer")
        );
    }
}
