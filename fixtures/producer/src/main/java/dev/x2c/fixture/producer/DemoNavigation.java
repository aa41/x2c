package dev.x2c.fixture.producer;

import android.app.Activity;
import dev.x2c.plugin.runtime.X2cRouter;

/** The same navigation code serves the plugin and the normal AAR build. */
final class DemoNavigation {
  private DemoNavigation() {}

  static void openComponentShowcase(Activity activity) {
    // Addressed by route: the target may be a delivered plugin or a bundled module.
    X2cRouter.open(activity, "x2c://dev.x2c.fixture.component-showcase");
  }
}
