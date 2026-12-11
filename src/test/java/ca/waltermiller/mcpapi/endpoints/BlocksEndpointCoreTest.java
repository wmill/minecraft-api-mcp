package ca.waltermiller.mcpapi.endpoints;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;

/**
 * Test class for BlocksEndpointCore to verify core functionality works without HTTP context
 */
public class BlocksEndpointCoreTest {

    @Mock
    private MinecraftServer mockServer;
    
    @Mock
    private Logger mockLogger;
    
    private BlocksEndpointCore core;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        core = new BlocksEndpointCore(mockServer, mockLogger);
    }

    @Test
    void testCoreCanBeInstantiated() {
        // Test that the core can be instantiated without issues
        assertNotNull(core, "BlocksEndpointCore should be instantiable");
    }
}