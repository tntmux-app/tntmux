package com.tntmux.buildlogic;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

import android.os.Build;
import androidx.test.platform.app.InstrumentationRegistry;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, manifest = Config.NONE)
public final class JvmRobolectricTest {
  @Test
  public void bootsThePinnedOfflineSdkWithAndroidxTest() {
    assertEquals("true", System.getProperty("robolectric.offline"));
    assertEquals(37, Build.VERSION.SDK_INT);
    assertNotNull(InstrumentationRegistry.getInstrumentation());
  }
}
