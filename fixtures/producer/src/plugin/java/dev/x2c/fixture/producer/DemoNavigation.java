package dev.x2c.fixture.producer;

import android.app.Activity;
import dev.x2c.plugin.runtime.X2cRouter;

/** Plugin delivery adapter; common business source does not depend on the plugin runtime. */
final class DemoNavigation {
  private DemoNavigation() {}

  static void openComponentShowcase(Activity activity) {
    // Entry page of the other plugin, addressed by route instead of its class name.
    X2cRouter.open(activity, "x2c://dev.x2c.fixture.component-showcase");
  }
}
