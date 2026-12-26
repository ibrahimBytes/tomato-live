package dev.tomato.tracking;

import org.junit.jupiter.api.Test;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class TrackingDomainTest {
    @Test void haversineAndClassification() {
        assertEquals(0,TrackingService.km(13.6,79.4,13.6,79.4),1e-9);
        assertEquals(111.2,TrackingService.km(0,0,1,0),0.3);
        assertEquals("DISPATCH_DELAY",TrackingService.delayReason("READY",true,false,false,60));
        assertEquals("AWAITING_RIDER",TrackingService.delayReason("READY",true,false,false,59));
        assertEquals("RIDER_OFFLINE",TrackingService.delayReason("PICKED_UP",true,true,false,1));
        assertEquals("NONE",TrackingService.delayReason("CANCELLED",false,false,false,10000));
    }
    @Test void supportUsesActualStatusAndHidesUnavailableEta() {
        var snap=new TrackingService.Snapshot(UUID.randomUUID(),"READY",null,null,null,"DISPATCH_DELAY",true);
        var text=SupportController.render(snap,SupportModel.Intent.DELAY);
        assertTrue(text.contains("No rider has been assigned"));
        assertTrue(text.contains("ETA is not available"));
        assertFalse(text.contains("delivered"));
    }
}
