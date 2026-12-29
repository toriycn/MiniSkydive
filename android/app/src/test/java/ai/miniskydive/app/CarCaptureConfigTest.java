package ai.miniskydive.app;
import ai.miniskydive.app.diagnostics.CarCaptureConfig;
import org.junit.Test;
import static org.junit.Assert.*;
public class CarCaptureConfigTest {
    @Test public void extractIndexAndGain() {
        short[] data=new short[24]; data[2]=1000; data[14]=-2000; data[0]=30000;
        float[] result=CarCaptureConfig.extract(data,2,12,2,2f);
        assertArrayEquals(new float[]{2000f/32768,-4000f/32768},result,0.000001f);
    }
    @Test public void clipWithoutWrap() {
        assertArrayEquals(new float[]{32767f/32768,-1f},CarCaptureConfig.extract(new short[]{32767,-32768},2,1,0,4f),0f);
    }
    @Test public void rejectWrongChannel() {
        assertThrows(IllegalArgumentException.class,()->CarCaptureConfig.extract(new short[12],1,12,12,1f));
    }
}
