package dev.x2c.fixture.consumer;

import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import dev.x2c.fixture.businessbase.BusinessBaseActivity;
import dev.x2c.fixture.normal.NormalDemoActivity;
import dev.x2c.plugin.runtime.X2cRouter;

/** One APK, three independently navigable demo experiences. */
public final class MainActivity extends BusinessBaseActivity {
  @Override
  protected void onCreate(Bundle state) {
    super.onCreate(state);
    getWindow().setStatusBarColor(0xFFF4F6FA);
    getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
    LinearLayout page = new LinearLayout(this);
    page.setOrientation(1);
    page.setPadding(dp(24), dp(32), dp(24), dp(32));
    page.setBackgroundColor(0xFFF4F6FA);
    page.addView(text("X²  LAB", 16, 0xFF5566DD));
    page.addView(text("三个 Demo，一个 APK", 27, 0xFF14213D));
    page.addView(text("能力验证 · 视频社区 · 标准集成", 15, 0xFF748096));
    status = text("", 13, 0xFF078568);
    page.addView(status);
    pluginCards.add(card(
        page,
        "01",
        "全能力实验室",
        "53 种 framework View · 布局属性 · 自定义 View\n资源、图片与宿主引用 · 四大组件",
        0xFF5865D8,
        () -> X2cRouter.open(this, "x2c://" + DynamicLibraryLoader.LAYOUT_PLUGIN_ID, null, routeFailure),
        false));
    pluginCards.add(card(
        page,
        "02",
        "哔哩哔哩风格首页",
        "推荐与分区 · 搜索 · 本地视频播放\n点赞、收藏、评论、关注与观看历史",
        0xFFFB7299,
        () ->
            X2cRouter.open(
                this, "x2c://" + DynamicLibraryLoader.COMPONENT_PLUGIN_ID + "/video", null,
                routeFailure),
        false));
    card(
        page,
        "03",
        "X2C API 工作台",
        "普通 AAR · 系统资源 · 字符串布局\nID、图片、inflate 与异常边界",
        0xFF119D91,
        () -> startActivity(new Intent(this, NormalDemoActivity.class)),
        true);
    TextView diagnostics = text("查看安装与版本信息", 14, 0xFF5865D8);
    diagnostics.setPadding(0, dp(20), 0, dp(16));
    diagnostics.setOnClickListener(
        v ->
            new android.app.AlertDialog.Builder(this)
                .setTitle("运行环境")
                .setMessage(DynamicLibraryLoader.installationSummary())
                .setPositiveButton("关闭", null)
                .show());
    page.addView(diagnostics);
    ScrollView scroll = new ScrollView(this);
    scroll.setFillViewport(true);
    scroll.addView(page);
    setContentView(scroll);
    DynamicLibraryLoader.addListener(renderPluginState);
    renderPluginState.run();
  }

  @Override
  protected void onDestroy() {
    DynamicLibraryLoader.removeListener(renderPluginState);
    super.onDestroy();
  }

  /** Shows why a route could not be opened instead of failing silently. */
  private final X2cRouter.Callback routeFailure =
      new X2cRouter.Callback() {
        @Override
        public void onOpened(X2cRouter.Request request) {}

        @Override
        public void onFailed(X2cRouter.Request request, String errorCode, Throwable error) {
          android.widget.Toast.makeText(
                  MainActivity.this, "无法打开 " + request + "：" + errorCode,
                  android.widget.Toast.LENGTH_LONG)
              .show();
        }
      };

  private TextView status;
  private final java.util.List<View> pluginCards = new java.util.ArrayList<>();
  private final Runnable renderPluginState = this::renderPluginState;

  /** Plugin entries stay disabled until the server configuration result made them loadable. */
  private void renderPluginState() {
    Throwable failure = HostApplication.getPluginFailure();
    if (failure == null) failure = DynamicLibraryLoader.failure();
    DynamicLibraryLoader.State state = DynamicLibraryLoader.state();
    boolean ready = failure == null && state == DynamicLibraryLoader.State.READY;
    if (failure != null) {
      status.setText("插件安装失败：" + failure);
      status.setTextColor(0xFFCE3A50);
    } else if (ready) {
      status.setText("● 插件已就绪 · 宿主 Application 共享");
      status.setTextColor(0xFF078568);
    } else {
      status.setText("○ 正在同步插件配置…");
      status.setTextColor(0xFF748096);
    }
    for (View card : pluginCards) {
      card.setEnabled(ready);
      card.setAlpha(ready ? 1f : .45f);
    }
  }

  private View card(
      LinearLayout page,
      String number,
      String title,
      String detail,
      int color,
      Runnable action,
      boolean enabled) {
    LinearLayout card = new LinearLayout(this);
    card.setOrientation(1);
    card.setPadding(dp(20), dp(14), dp(20), dp(14));
    GradientDrawable bg = new GradientDrawable();
    bg.setColor(Color.WHITE);
    bg.setCornerRadius(dp(20));
    card.setBackground(bg);
    card.addView(text(number + "  /  DEMO                              →", 11, color));
    card.addView(text(title, 21, 0xFF14213D));
    card.addView(text(detail, 13, 0xFF748096));
    card.setClickable(true);
    card.setEnabled(enabled);
    card.setAlpha(enabled ? 1f : .45f);
    card.setContentDescription(title);
    card.setOnClickListener(v -> action.run());
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
    lp.topMargin = dp(20);
    page.addView(card, lp);
    return card;
  }

  private TextView text(String value, int size, int color) {
    TextView t = new TextView(this);
    t.setText(value);
    t.setTextSize(size);
    t.setTextColor(color);
    t.setPadding(0, dp(5), 0, dp(5));
    if (size >= 22) t.setTypeface(Typeface.DEFAULT_BOLD);
    return t;
  }

  private int dp(int value) {
    return Math.round(value * getResources().getDisplayMetrics().density);
  }
}
