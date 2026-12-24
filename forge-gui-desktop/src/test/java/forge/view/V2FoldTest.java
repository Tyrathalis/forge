package forge.view;

import org.testng.AssertJUnit;
import org.testng.annotations.Test;

public class V2FoldTest {
    @Test
    public void aLineHoldsNoEngineId() {
        AssertJUnit.assertEquals("Static Effect|Grizzly Bears 2/2|life 40",
                V2Fold.plain("Static Effect #5548|Grizzly Bears (12) 2/2|life 40"));
        AssertJUnit.assertEquals(V2Fold.plain("Effect of Exhaustion #7 (7)"), V2Fold.plain("Effect of Exhaustion #90 (90)"));
    }
}
