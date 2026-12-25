package dev.x2c.compiler.resource;

import static dev.x2c.compiler.resource.CollectionSupport.entry;
import static dev.x2c.compiler.resource.CollectionSupport.mapOfEntries;
import static dev.x2c.compiler.resource.CollectionSupport.setOf;
import static dev.x2c.compiler.resource.FrameworkViewRegistry.*;
import static dev.x2c.compiler.resource.JavaExpressions.*;
import static dev.x2c.compiler.resource.ResourceValueParser.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Emits one validated layout tree as deterministic Java statements. */
final class LayoutEmitter {
  /**
   * Source characters after which the children of a container move into helper methods. One Java
   * method is limited to 64 KB of bytecode; generated layout statements compile to about 0.15 bytes
   * per source character, so this leaves a wide margin and keeps ordinary layouts in one method.
   */
  private static final int MAX_METHOD_SOURCE = 64 * 1024;

  /** Statements of the method being written; replaced while a subtree is buffered. */
  private JavaSource out;
  private final List<String> helpers = new ArrayList<String>();
  private final Model model;
  private final boolean pluginMode;
  private int nextId;

  LayoutEmitter(JavaSource out, Model model, boolean pluginMode) {
    this.out = out;
    this.model = model;
    this.pluginMode = pluginMode;
  }

  private String layoutName = "";

  /** Writes the statements of one layout method and returns the variable of its root View. */
  String emitRoot(LayoutNode node, String runtimeParentVariable, String layoutName) {
    this.layoutName = layoutName;
    return emit(node, null, null, runtimeParentVariable);
  }

  /** Writes the methods {@link #emitRoot} moved large subtrees into; none for most layouts. */
  void emitHelpers() {
    for (String helper : helpers) {
      out.blank();
      out.append(helper);
    }
  }

  /**
   * Emits every child of {@code node} into {@code variable}. A subtree only shares the Context and
   * its parent View with the rest of the layout, so runs of siblings can move into methods of their
   * own when the method would become too large.
   */
  private void emitChildren(LayoutNode node, String variable, int ownSource) {
    JavaSource method = out;
    List<String> parts = new ArrayList<String>();
    for (LayoutNode child : node.children) {
      out = method.fragment();
      emit(child, node, variable, null);
      parts.add(out.toString());
    }
    // A single View is never divided; its children get at least half of the method.
    int available = Math.max(MAX_METHOD_SOURCE - ownSource, MAX_METHOD_SOURCE / 2);
    while (length(parts) > available) {
      parts = moveToHelpers(parts, node.javaType, variable, method);
    }
    out = method;
    for (String part : parts) {
      out.append(part);
    }
  }

  /** Groups consecutive parts into helper methods and returns the calls that replace them. */
  private List<String> moveToHelpers(
      List<String> parts, String parentType, String parentVariable, JavaSource method) {
    List<String> calls = new ArrayList<String>();
    int index = 0;
    while (index < parts.size()) {
      StringBuilder body = new StringBuilder(parts.get(index++));
      while (index < parts.size()
          && body.length() + parts.get(index).length() <= MAX_METHOD_SOURCE) {
        body.append(parts.get(index++));
      }
      // '$' cannot occur in a resource name, so helpers never overload another layout's method.
      String name = javaName(layoutName) + "$part" + helpers.size();
      JavaSource helper = method.fragment();
      helper.unindent();
      helper.open(
          "private static void " + name + "(Context context, " + parentType + " " + parentVariable
              + ")");
      helper.append(body);
      helper.close();
      helpers.add(helper.toString());
      JavaSource call = method.fragment();
      call.line(name + "(context, " + parentVariable + ");");
      calls.add(call.toString());
    }
    return calls;
  }

  private static int length(List<String> parts) {
    int length = 0;
    for (String part : parts) length += part.length();
    return length;
  }

  private String emit(
      LayoutNode node,
      LayoutNode parentNode,
      String parentVariable,
      String runtimeParentVariable) {
    int start = out.length();
    String variable = "view" + nextId++;
    out.line(node.javaType + " " + variable + " = " + constructorExpression(node) + ";");
    applyProperties(node, variable);
    String params = null;
    if (parentNode == null) {
      emitRootLayoutParams(node, variable, runtimeParentVariable);
    } else {
      params = emitLayoutParams(node, parentNode, variable);
    }
    emitChildren(node, variable, out.length() - start);
    if (node.tag.equals("RadioGroup") && node.attributes.containsKey("checkedButton")) {
      out.line(variable + ".check(" + idExpression(node.attributes.get("checkedButton")) + ");");
    }
    if (node.container() != null && node.container().childrenFinishedSetter() != null) {
      out.line(variable + "." + node.container().childrenFinishedSetter() + "();");
    }
    if (parentNode != null) {
      out.line(parentVariable + ".addView(" + variable + ", " + params + ");");
    }
    return variable;
  }

  private void emitRootLayoutParams(
      LayoutNode node, String variable, String runtimeParentVariable) {
    if (runtimeParentVariable == null) {
      emitGenericRootLayoutParams(node, variable);
      return;
    }
    out.open("if (" + runtimeParentVariable + " == null)");
    emitGenericRootLayoutParams(node, variable);
    out.close();
    for (CustomViewRegistry.ViewSpec parent : model.customViews.containerViews()) {
      out.open("else if (" + runtimeParentVariable + " instanceof " + parent.className() + ")");
      String params = emitCustomLayoutParams(node, parent, variable);
      out.line(variable + ".setLayoutParams(" + params + ");");
      out.close();
    }
    emitFrameworkRootBranch(node, variable, runtimeParentVariable,
        "ActionMenuView", FrameworkParentKind.ACTION_MENU);
    emitFrameworkRootBranch(node, variable, runtimeParentVariable,
        "TableLayout", FrameworkParentKind.TABLE);
    emitFrameworkRootBranch(node, variable, runtimeParentVariable,
        "TableRow", FrameworkParentKind.TABLE_ROW);
    emitFrameworkRootBranch(node, variable, runtimeParentVariable,
        "RadioGroup", FrameworkParentKind.RADIO);
    emitFrameworkRootBranch(node, variable, runtimeParentVariable,
        "LinearLayout", FrameworkParentKind.LINEAR);
    emitFrameworkRootBranch(node, variable, runtimeParentVariable,
        "Toolbar", FrameworkParentKind.TOOLBAR);
    emitFrameworkRootBranch(node, variable, runtimeParentVariable,
        "FrameLayout", FrameworkParentKind.FRAME);
    emitFrameworkRootBranch(node, variable, runtimeParentVariable,
        "RelativeLayout", FrameworkParentKind.RELATIVE);
    emitFrameworkRootBranch(node, variable, runtimeParentVariable,
        "GridLayout", FrameworkParentKind.GRID);
    emitFrameworkRootBranch(node, variable, runtimeParentVariable,
        "AbsoluteLayout", FrameworkParentKind.ABSOLUTE);
    out.open("else");
    if (hasParentSpecificRootAttributes(node)) {
      emitFallbackRootLayoutParams(node, variable, runtimeParentVariable);
    } else {
      emitGenericRootLayoutParams(node, variable);
    }
    out.close();
  }

  /**
   * A root with parent-specific attributes inflated into an undeclared parent (for example a
   * RecyclerView item). LayoutInflater would ask the parent to parse the AttributeSet; generated
   * code cannot, so it keeps size and margins, which the parent's generateLayoutParams converts,
   * and reports the attributes it had to drop instead of crashing the inflation.
   */
  private void emitFallbackRootLayoutParams(
      LayoutNode node, String variable, String runtimeParentVariable) {
    String params = variable + "Params";
    out.line(
        "ViewGroup.MarginLayoutParams "
            + params
            + " = new ViewGroup.MarginLayoutParams("
            + sizeExpression(node.attributes.get("layout_width"))
            + ", "
            + sizeExpression(node.attributes.get("layout_height"))
            + ");");
    emitMargins(node, params);
    out.line(variable + ".setLayoutParams(" + params + ");");
    out.line(
        "dev.x2c.runtime.X2cMonitor.report(dev.x2c.runtime.X2cEvent.builder(\"x2c.layout.params\")"
            + ".failure(\"LAYOUT_PARAMS_FALLBACK\", null)"
            + ".attribute(\"parent\", "
            + runtimeParentVariable
            + ".getClass().getName())"
            + ".attribute(\"layout\", "
            + javaString(layoutName)
            + ").attribute(\"view\", "
            + javaString(node.tag)
            + "));");
  }

  private void emitFrameworkRootBranch(
      LayoutNode node,
      String variable,
      String runtimeParentVariable,
      String parentType,
      FrameworkParentKind kind) {
    out.open("else if (" + runtimeParentVariable + " instanceof " + parentType + ")");
    String params = emitFrameworkLayoutParams(node, kind, variable);
    out.line(variable + ".setLayoutParams(" + params + ");");
    out.close();
  }

  private void emitGenericRootLayoutParams(LayoutNode node, String variable) {
    out.line(
        variable
            + ".setLayoutParams(new ViewGroup.LayoutParams("
            + sizeExpression(node.attributes.get("layout_width"))
            + ", "
            + sizeExpression(node.attributes.get("layout_height"))
            + "));");
  }

  private boolean hasParentSpecificRootAttributes(LayoutNode node) {
    if (!node.rootLayoutAttributesByParentClass.isEmpty()) {
      return true;
    }
    for (String attribute : node.attributes.keySet()) {
      if (attribute.startsWith("layout_")
          && !setOf("layout_width", "layout_height").contains(attribute)) {
        return true;
      }
    }
    return false;
  }

  private String emitLayoutParams(LayoutNode node, LayoutNode parent, String variable) {
    if (FRAMEWORK_CONTAINERS.contains(parent.tag)) {
      return emitFrameworkLayoutParams(node, frameworkParentKind(parent.tag), variable);
    }
    if (parent.customView == null || parent.container() == null) {
      throw new IllegalStateException("Parent is not a ViewGroup: " + parent.tag);
    }
    return emitCustomLayoutParams(node, parent.customView, variable);
  }

  private String emitFrameworkLayoutParams(
      LayoutNode node, FrameworkParentKind kind, String variable) {
    String params = variable + "Params";
    String width = sizeExpression(node.attributes.get("layout_width"));
    String height = sizeExpression(node.attributes.get("layout_height"));
    switch (kind) {
        case LINEAR:
          emitLinearLayoutParams("LinearLayout.LayoutParams", node, params, width, height);
          break;
        case TABLE:
          emitLinearLayoutParams("TableLayout.LayoutParams", node, params, width, height);
          break;
        case TABLE_ROW:
          emitLinearLayoutParams("TableRow.LayoutParams", node, params, width, height);
          if (node.attributes.containsKey("layout_column")) {
            out.line(
                params
                    + ".column = "
                    + integerExpression(node.attributes.get("layout_column"))
                    + ";");
          }
          if (node.attributes.containsKey("layout_span")) {
            out.line(
                params + ".span = " + integerExpression(node.attributes.get("layout_span")) + ";");
          }
          break;
        case RADIO:
          emitLinearLayoutParams("RadioGroup.LayoutParams", node, params, width, height);
          break;
        case FRAME:
          out.line(
              "FrameLayout.LayoutParams "
                  + params
                  + " = new FrameLayout.LayoutParams("
                  + width
                  + ", "
                  + height
                  + ");");
          emitMargins(node, params);
          if (node.attributes.containsKey("layout_gravity")) {
            out.line(
                params
                    + ".gravity = "
                    + gravityExpression(node.attributes.get("layout_gravity"))
                    + ";");
          }
          break;
        case RELATIVE:
          out.line(
              "RelativeLayout.LayoutParams "
                  + params
                  + " = new RelativeLayout.LayoutParams("
                  + width
                  + ", "
                  + height
                  + ");");
          emitMargins(node, params);
          emitRelativeLayoutRules(node, params);
          break;
        case GRID:
          emitGridLayoutParams(node, params, width, height);
          break;
        case ABSOLUTE:
          out.line(
              "AbsoluteLayout.LayoutParams "
                  + params
                  + " = new AbsoluteLayout.LayoutParams("
                  + width
                  + ", "
                  + height
                  + ", "
                  + roundedDimension(node.attributes.getOrDefault("layout_x", "0px"))
                  + ", "
                  + roundedDimension(node.attributes.getOrDefault("layout_y", "0px"))
                  + ");");
          break;
        case TOOLBAR:
          out.line(
              "Toolbar.LayoutParams "
                  + params
                  + " = new Toolbar.LayoutParams("
                  + width
                  + ", "
                  + height
                  + ");");
          emitMargins(node, params);
          if (node.attributes.containsKey("layout_gravity")) {
            out.line(
                params
                    + ".gravity = "
                    + gravityExpression(node.attributes.get("layout_gravity"))
                    + ";");
          }
          break;
        case ACTION_MENU:
          out.line(
              "ActionMenuView.LayoutParams "
                  + params
                  + " = new ActionMenuView.LayoutParams("
                  + width
                  + ", "
                  + height
                  + ");");
          emitMargins(node, params);
          if (node.attributes.containsKey("layout_gravity")) {
            out.line(
                params
                    + ".gravity = "
                    + gravityExpression(node.attributes.get("layout_gravity"))
                    + ";");
          }
          break;
        default:
          throw new IllegalStateException("Unhandled X2C compiler case: " + kind);
    }
    return params;
  }

  private String emitCustomLayoutParams(
      LayoutNode node, CustomViewRegistry.ViewSpec parent, String variable) {
    String params = variable + "Params";
    String width = sizeExpression(node.attributes.get("layout_width"));
    String height = sizeExpression(node.attributes.get("layout_height"));
    CustomViewRegistry.ContainerSpec container = parent.container();
    if (container.layoutParamsFactoryClass() == null) {
      out.line(
          container.layoutParamsClass()
              + " "
              + params
              + " = new "
              + container.layoutParamsClass()
              + "("
              + width
              + ", "
              + height
              + ");");
    } else {
      out.line(
          container.layoutParamsClass()
              + " "
              + params
              + " = "
              + container.layoutParamsFactoryClass()
              + "."
              + container.layoutParamsFactoryMethod()
              + "(context, "
              + width
              + ", "
              + height
              + ");");
    }
    if (container.marginLayoutParams()) {
      emitMargins(node, params);
    }
    for (CustomAttributeValue attribute : node.layoutAttributes.values()) {
      emitCustomAssignment(params, attribute);
    }
    Map<String, CustomAttributeValue> rootAttributes =
        node.rootLayoutAttributesByParentClass.get(parent.className());
    if (rootAttributes != null) {
      for (CustomAttributeValue attribute : rootAttributes.values()) {
        emitCustomAssignment(params, attribute);
      }
    }
    return params;
  }

  private void emitLinearLayoutParams(
      String type, LayoutNode node, String params, String width, String height) {
    String weight =
        node.attributes.containsKey("layout_weight")
            ? floatExpression(node.attributes.get("layout_weight"))
            : "0.0f";
    out.line(
        type + " " + params + " = new " + type + "(" + width + ", " + height + ", " + weight
            + ");");
    emitMargins(node, params);
    if (node.attributes.containsKey("layout_gravity")) {
      out.line(
          params + ".gravity = " + gravityExpression(node.attributes.get("layout_gravity")) + ";");
    }
  }

  private void emitRelativeLayoutRules(LayoutNode node, String params) {
    Map<String, String> anchoredRules =
        mapOfEntries(
            entry("layout_above", "ABOVE"),
            entry("layout_below", "BELOW"),
            entry("layout_toLeftOf", "LEFT_OF"),
            entry("layout_toRightOf", "RIGHT_OF"),
            entry("layout_toStartOf", "START_OF"),
            entry("layout_toEndOf", "END_OF"),
            entry("layout_alignLeft", "ALIGN_LEFT"),
            entry("layout_alignTop", "ALIGN_TOP"),
            entry("layout_alignRight", "ALIGN_RIGHT"),
            entry("layout_alignBottom", "ALIGN_BOTTOM"),
            entry("layout_alignStart", "ALIGN_START"),
            entry("layout_alignEnd", "ALIGN_END"),
            entry("layout_alignBaseline", "ALIGN_BASELINE"));
    for (Map.Entry<String, String> rule : anchoredRules.entrySet()) {
      if (node.attributes.containsKey(rule.getKey())) {
        out.line(
            params
                + ".addRule(RelativeLayout."
                + rule.getValue()
                + ", "
                + idExpression(node.attributes.get(rule.getKey()))
                + ");");
      }
    }
    Map<String, String> booleanRules =
        mapOfEntries(
            entry("layout_alignParentLeft", "ALIGN_PARENT_LEFT"),
            entry("layout_alignParentTop", "ALIGN_PARENT_TOP"),
            entry("layout_alignParentRight", "ALIGN_PARENT_RIGHT"),
            entry("layout_alignParentBottom", "ALIGN_PARENT_BOTTOM"),
            entry("layout_alignParentStart", "ALIGN_PARENT_START"),
            entry("layout_alignParentEnd", "ALIGN_PARENT_END"),
            entry("layout_centerHorizontal", "CENTER_HORIZONTAL"),
            entry("layout_centerVertical", "CENTER_VERTICAL"),
            entry("layout_centerInParent", "CENTER_IN_PARENT"));
    for (Map.Entry<String, String> rule : booleanRules.entrySet()) {
      if (node.attributes.containsKey(rule.getKey())) {
        String value = node.attributes.get(rule.getKey());
        if (value.startsWith("@bool/")) {
          out.open("if (" + booleanExpression(value) + ")");
          out.line(params + ".addRule(RelativeLayout." + rule.getValue() + ");");
          out.close();
        } else if (Boolean.parseBoolean(value)) {
          out.line(params + ".addRule(RelativeLayout." + rule.getValue() + ");");
        }
      }
    }
    if (node.attributes.containsKey("layout_alignWithParentIfMissing")) {
      out.line(
          params
              + ".alignWithParent = "
              + booleanExpression(node.attributes.get("layout_alignWithParentIfMissing"))
              + ";");
    }
  }

  private void emitGridLayoutParams(LayoutNode node, String params, String width, String height) {
    out.line("GridLayout.LayoutParams " + params + " = new GridLayout.LayoutParams();");
    out.line(params + ".width = " + width + ";");
    out.line(params + ".height = " + height + ";");
    emitMargins(node, params);
    emitGridSpec(node, params, "row");
    emitGridSpec(node, params, "column");
    if (node.attributes.containsKey("layout_gravity")) {
      out.line(
          params
              + ".setGravity("
              + gravityExpression(node.attributes.get("layout_gravity"))
              + ");");
    }
  }

  private void emitGridSpec(LayoutNode node, String params, String axis) {
    String startName = "layout_" + axis;
    String spanName = startName + "Span";
    String weightName = startName + "Weight";
    if (!node.attributes.containsKey(startName)
        && !node.attributes.containsKey(spanName)
        && !node.attributes.containsKey(weightName)) {
      return;
    }
    String start =
        node.attributes.containsKey(startName)
            ? integerExpression(node.attributes.get(startName))
            : "GridLayout.UNDEFINED";
    String span =
        node.attributes.containsKey(spanName)
            ? integerExpression(node.attributes.get(spanName))
            : "1";
    String field = axis + "Spec";
    if (node.attributes.containsKey(weightName)) {
      out.line(
          params
              + "."
              + field
              + " = GridLayout.spec("
              + start
              + ", "
              + span
              + ", "
              + floatExpression(node.attributes.get(weightName))
              + ");");
    } else {
      out.line(params + "." + field + " = GridLayout.spec(" + start + ", " + span + ");");
    }
  }

  private void applyProperties(LayoutNode node, String variable) {
    Map<String, String> attrs = node.attributes;
    if (attrs.containsKey("id")) {
      out.line(variable + ".setId(" + idExpression(attrs.get("id")) + ");");
    }
    emitFrameworkContainerProperties(node, variable);
    // View's XML constructor applies the background before padding: setBackground() replaces the
    // padding with the drawable's padding (9-patch, inset, layer-list, shape <padding>), and the
    // explicit padding attributes are applied on top of it.
    emitCommon(attrs, variable, TEXT_VIEW_TAGS.contains(node.tag));
    emitPadding(attrs, variable);
    if (attrs.containsKey("gravity")) {
      out.line(variable + ".setGravity(" + gravityExpression(attrs.get("gravity")) + ");");
    }
    if (TEXT_VIEW_TAGS.contains(node.tag)) {
      if (attrs.containsKey("text")) {
        out.line(variable + ".setText(" + textExpression(attrs.get("text")) + ");");
      }
      if (attrs.containsKey("textColor")) {
        out.line(
            variable + ".setTextColor(" + colorStateListExpression(attrs.get("textColor")) + ");");
      }
      if (attrs.containsKey("textSize")) {
        String value = attrs.get("textSize");
        if (isFrameworkThemeAttribute(value)) {
          out.line(
              variable
                  + ".setTextSize(TypedValue.COMPLEX_UNIT_PX, "
                  + dimensionValueExpression(value)
                  + ");");
        } else if (value.startsWith("@dimen/")) {
          out.line(
              variable
                  + ".setTextSize(TypedValue.COMPLEX_UNIT_PX, "
                  + dimenReference(value)
                  + ");");
        } else {
          Dimension dimen = parseDimension(null, value);
          out.line(
              variable
                  + ".setTextSize("
                  + typedValueUnit(dimen.unit)
                  + ", "
                  + floatLiteral(dimen.value)
                  + ");");
        }
      }
      String singleLine = attrs.get("singleLine");
      if (singleLine != null && !singleLine.equals("true")) {
        // As a setter this also resets the line counts, which the XML attribute leaves alone.
        out.line(variable + ".setSingleLine(false);");
      }
      if (attrs.containsKey("maxLines")) {
        out.line(variable + ".setMaxLines(" + integerExpression(attrs.get("maxLines")) + ");");
      }
      if (attrs.containsKey("minLines")) {
        out.line(variable + ".setMinLines(" + integerExpression(attrs.get("minLines")) + ");");
      }
      if (attrs.containsKey("lines")) {
        out.line(variable + ".setLines(" + integerExpression(attrs.get("lines")) + ");");
      }
      emitTextProperties(node, variable);
    } else if (IMAGE_VIEW_TAGS.contains(node.tag)) {
      if (attrs.containsKey("src") && isFrameworkThemeAttribute(attrs.get("src"))) {
        out.line(variable + ".setImageDrawable(" + drawableValueExpression(attrs.get("src")) + ");");
      } else if (attrs.containsKey("src")) {
        String source = referenceName(attrs.get("src"), "drawable");
        if (pluginMode && model.bitmaps.containsKey(source)) {
          out.line("X2cImages.load(" + variable + ", " + javaString(source) + ");");
        } else {
          out.line(variable + ".setImageDrawable(" + drawableExpression(source) + ");");
        }
      }
      if (attrs.containsKey("scaleType")) {
        out.line(
            variable
                + ".setScaleType(ImageView.ScaleType."
                + scaleTypeConstant(attrs.get("scaleType"))
                + ");");
      }
      if (attrs.containsKey("adjustViewBounds")) {
        out.line(
            variable
                + ".setAdjustViewBounds("
                + booleanExpression(attrs.get("adjustViewBounds"))
                + ");");
      }
      emitBooleanSetter(attrs, variable, "cropToPadding", "setCropToPadding");
      if (attrs.containsKey("imageTint")) {
        out.line(
            variable
                + ".setImageTintList("
                + colorStateListExpression(attrs.get("imageTint"))
                + ");");
      }
    } else if (PROGRESS_TAGS.contains(node.tag)) {
      emitProgressProperties(node, variable);
    }
    for (CustomAttributeValue customAttribute : node.customAttributes.values()) {
      emitCustomAssignment(variable, customAttribute);
    }
  }

  private void emitFrameworkContainerProperties(LayoutNode node, String variable) {
    Map<String, String> attrs = node.attributes;
    if (setOf("LinearLayout", "TableRow", "RadioGroup").contains(node.tag)) {
      // Absent, it keeps the widget's own default: RadioGroup is vertical, and a custom View may
      // choose its orientation in the constructor.
      if (attrs.containsKey("orientation")) {
        out.line(
            variable
                + ".setOrientation(LinearLayout."
                + attrs.get("orientation").toUpperCase(Locale.ROOT)
                + ");");
      }
      if (attrs.containsKey("weightSum")) {
        out.line(variable + ".setWeightSum(" + floatExpression(attrs.get("weightSum")) + ");");
      }
      emitBooleanSetter(attrs, variable, "baselineAligned", "setBaselineAligned");
      if (attrs.containsKey("baselineAlignedChildIndex")) {
        out.line(
            variable
                + ".setBaselineAlignedChildIndex("
                + integerExpression(attrs.get("baselineAlignedChildIndex"))
                + ");");
      }
      emitBooleanSetter(
          attrs, variable, "measureWithLargestChild", "setMeasureWithLargestChildEnabled");
    } else if (node.tag.equals("TableLayout")) {
      if (attrs.containsKey("weightSum")) {
        out.line(variable + ".setWeightSum(" + floatExpression(attrs.get("weightSum")) + ");");
      }
      emitTableColumns(
          attrs, variable, "stretchColumns", "setColumnStretchable", "setStretchAllColumns");
      emitTableColumns(
          attrs, variable, "shrinkColumns", "setColumnShrinkable", "setShrinkAllColumns");
      emitTableColumns(attrs, variable, "collapseColumns", "setColumnCollapsed", null);
    } else if (setOf("FrameLayout", "ViewAnimator", "ViewFlipper").contains(node.tag)) {
      if (attrs.containsKey("foregroundGravity")) {
        out.line(
            variable
                + ".setForegroundGravity("
                + gravityExpression(attrs.get("foregroundGravity"))
                + ");");
      }
      emitBooleanSetter(attrs, variable, "measureAllChildren", "setMeasureAllChildren");
    } else if (node.tag.equals("RelativeLayout") && attrs.containsKey("ignoreGravity")) {
      out.line(variable + ".setIgnoreGravity(" + idExpression(attrs.get("ignoreGravity")) + ");");
    } else if (node.tag.equals("GridLayout")) {
      if (attrs.containsKey("orientation")) {
        out.line(
            variable
                + ".setOrientation(GridLayout."
                + attrs.get("orientation").toUpperCase(Locale.ROOT)
                + ");");
      }
      if (attrs.containsKey("rowCount")) {
        out.line(variable + ".setRowCount(" + integerExpression(attrs.get("rowCount")) + ");");
      }
      if (attrs.containsKey("columnCount")) {
        out.line(
            variable + ".setColumnCount(" + integerExpression(attrs.get("columnCount")) + ");");
      }
      emitBooleanSetter(attrs, variable, "useDefaultMargins", "setUseDefaultMargins");
      emitBooleanSetter(attrs, variable, "rowOrderPreserved", "setRowOrderPreserved");
      emitBooleanSetter(attrs, variable, "columnOrderPreserved", "setColumnOrderPreserved");
      if (attrs.containsKey("alignmentMode")) {
        out.line(
            variable
                + ".setAlignmentMode(GridLayout."
                + (attrs.get("alignmentMode").equals("alignBounds")
                    ? "ALIGN_BOUNDS"
                    : "ALIGN_MARGINS")
                + ");");
      }
    } else if (node.tag.equals("ScrollView") || node.tag.equals("HorizontalScrollView")) {
      emitBooleanSetter(attrs, variable, "fillViewport", "setFillViewport");
      emitBooleanSetter(attrs, variable, "smoothScrollingEnabled", "setSmoothScrollingEnabled");
    }
    if (FRAMEWORK_CONTAINERS.contains(node.tag)) {
      emitBooleanSetter(attrs, variable, "clipChildren", "setClipChildren");
      emitBooleanSetter(attrs, variable, "clipToPadding", "setClipToPadding");
      emitBooleanSetter(
          attrs, variable, "motionEventSplittingEnabled", "setMotionEventSplittingEnabled");
    }
  }

  private void emitTableColumns(
      Map<String, String> attrs,
      String variable,
      String attribute,
      String setter,
      String allSetter) {
    if (!attrs.containsKey(attribute)) {
      return;
    }
    String value = attrs.get(attribute);
    if (value.equals("*")) {
      out.line(variable + "." + allSetter + "(true);");
      return;
    }
    for (String column : value.split(",")) {
      out.line(variable + "." + setter + "(" + column.trim() + ", true);");
    }
  }

  private void emitTextProperties(LayoutNode node, String variable) {
    Map<String, String> attrs = node.attributes;
    if (attrs.containsKey("textStyle")) {
      out.line(
          variable
              + ".setTypeface("
              + variable
              + ".getTypeface(), "
              + textStyleExpression(attrs.get("textStyle"))
              + ");");
    }
    if (attrs.containsKey("hint")) {
      out.line(variable + ".setHint(" + textExpression(attrs.get("hint")) + ");");
    }
    if (attrs.containsKey("textColorHint")) {
      out.line(
          variable
              + ".setHintTextColor("
              + colorStateListExpression(attrs.get("textColorHint"))
              + ");");
    }
    emitSingleLine(node, variable);
    // View itself has no android:enabled; only TextView reads it.
    emitBooleanSetter(attrs, variable, "enabled", "setEnabled");
    emitBooleanSetter(attrs, variable, "includeFontPadding", "setIncludeFontPadding");
    emitBooleanSetter(attrs, variable, "textAllCaps", "setAllCaps");
    emitBooleanSetter(attrs, variable, "textIsSelectable", "setTextIsSelectable");
    emitBooleanSetter(attrs, variable, "selectAllOnFocus", "setSelectAllOnFocus");
    if (attrs.containsKey("ellipsize")) {
      String value = attrs.get("ellipsize");
      out.line(
          variable
              + ".setEllipsize("
              + (value.equals("none")
                  ? "null"
                  : "TextUtils.TruncateAt." + value.toUpperCase(Locale.ROOT))
              + ");");
    }
    emitFloatSetter(attrs, variable, "letterSpacing", "setLetterSpacing");
    if (attrs.containsKey("lineSpacingExtra") || attrs.containsKey("lineSpacingMultiplier")) {
      out.line(
          variable
              + ".setLineSpacing("
              + dimensionValueExpression(attrs.getOrDefault("lineSpacingExtra", "0px"))
              + ", "
              + floatExpression(attrs.getOrDefault("lineSpacingMultiplier", "1"))
              + ");");
    }
    if (attrs.containsKey("inputType")) {
      out.line(
          variable
              + ".setInputType("
              + integerFlagsExpression(attrs.get("inputType"), true)
              + ");");
    }
    if (attrs.containsKey("imeOptions")) {
      out.line(
          variable
              + ".setImeOptions("
              + integerFlagsExpression(attrs.get("imeOptions"), false)
              + ");");
    }
    boolean hasAbsoluteDrawables = attrs.containsKey("drawableLeft")
        || attrs.containsKey("drawableRight")
        || attrs.containsKey("drawableTop")
        || attrs.containsKey("drawableBottom");
    if (hasAbsoluteDrawables) {
      out.line(
          variable + ".setCompoundDrawablesWithIntrinsicBounds("
              + optionalCompoundDrawable(attrs.get("drawableLeft")) + ", "
              + optionalCompoundDrawable(attrs.get("drawableTop")) + ", "
              + optionalCompoundDrawable(attrs.get("drawableRight")) + ", "
              + optionalCompoundDrawable(attrs.get("drawableBottom")) + ");");
    }
    boolean hasRelativeDrawables = attrs.containsKey("drawableStart")
        || attrs.containsKey("drawableEnd");
    if (hasRelativeDrawables) {
      out.line(
          variable + ".setCompoundDrawablesRelativeWithIntrinsicBounds("
              + optionalCompoundDrawable(attrs.get("drawableStart")) + ", "
              + optionalCompoundDrawable(attrs.get("drawableTop")) + ", "
              + optionalCompoundDrawable(attrs.get("drawableEnd")) + ", "
              + optionalCompoundDrawable(attrs.get("drawableBottom")) + ");");
    }
    if (attrs.containsKey("drawablePadding")) {
      out.line(variable + ".setCompoundDrawablePadding("
          + roundedDimension(attrs.get("drawablePadding")) + ");");
    }
    if ((COMPOUND_BUTTON_TAGS.contains(node.tag) || node.tag.equals("CheckedTextView"))
        && attrs.containsKey("checked")) {
      out.line(variable + ".setChecked(" + booleanExpression(attrs.get("checked")) + ");");
    }
    if (COMPOUND_BUTTON_TAGS.contains(node.tag) && attrs.containsKey("buttonTint")) {
      out.line(
          variable
              + ".setButtonTintList("
              + colorStateListExpression(attrs.get("buttonTint"))
              + ");");
    }
  }

  /**
   * {@code singleLine="true"} overrides the line counts, so it is applied after them. Like the XML
   * constructor it truncates read-only text at the end unless {@code ellipsize} says otherwise.
   */
  private void emitSingleLine(LayoutNode node, String variable) {
    String value = node.attributes.get("singleLine");
    if (value == null || value.equals("false")) return;
    boolean conditional = !value.equals("true");
    if (conditional) out.open("if (" + booleanExpression(value) + ")");
    out.line(variable + ".setSingleLine(true);");
    if (!node.attributes.containsKey("ellipsize") && !node.attributes.containsKey("inputType")) {
      out.line("if (" + variable + ".getKeyListener() == null) "
          + variable + ".setEllipsize(TextUtils.TruncateAt.END);");
    }
    if (conditional) out.close();
  }

  private void emitProgressProperties(LayoutNode node, String variable) {
    Map<String, String> attrs = node.attributes;
    if (attrs.containsKey("max"))
      out.line(variable + ".setMax(" + integerExpression(attrs.get("max")) + ");");
    if (attrs.containsKey("progress"))
      out.line(variable + ".setProgress(" + integerExpression(attrs.get("progress")) + ");");
    if (attrs.containsKey("secondaryProgress"))
      out.line(
          variable
              + ".setSecondaryProgress("
              + integerExpression(attrs.get("secondaryProgress"))
              + ");");
    emitBooleanSetter(attrs, variable, "indeterminate", "setIndeterminate");
    if (attrs.containsKey("progressTint")) {
      out.line(
          variable
              + ".setProgressTintList("
              + colorStateListExpression(attrs.get("progressTint"))
              + ");");
    }
    if (node.tag.equals("SeekBar") && attrs.containsKey("thumb")) {
      out.line(
          variable
              + ".setThumb("
              + drawableValueExpression(attrs.get("thumb"))
              + ");");
    }
    if (node.tag.equals("RatingBar")) {
      // The rating is stored in steps, so stars and step size have to be known first.
      if (attrs.containsKey("numStars"))
        out.line(variable + ".setNumStars(" + integerExpression(attrs.get("numStars")) + ");");
      if (attrs.containsKey("numStars") || attrs.containsKey("stepSize"))
        out.line(variable + ".setStepSize("
            + floatExpression(attrs.getOrDefault("stepSize", "0.5")) + ");");
      if (attrs.containsKey("rating"))
        out.line(variable + ".setRating(" + floatExpression(attrs.get("rating")) + ");");
      emitBooleanSetter(attrs, variable, "isIndicator", "setIsIndicator");
    }
  }

  private void emitCustomAssignment(String target, CustomAttributeValue attribute) {
    String expression = customAttributeExpression(attribute);
    if (attribute.spec.setter() != null) {
      out.line(target + "." + attribute.spec.setter() + "(" + expression + ");");
    } else {
      out.line(target + "." + attribute.spec.field() + " = " + expression + ";");
    }
  }

  /** {@code text}: TextView keeps its own minimum size besides the one of View. */
  private void emitCommon(Map<String, String> attrs, String variable, boolean text) {
    if (attrs.containsKey("background")) {
      String value = attrs.get("background");
      if (value.startsWith("@color/") || value.startsWith("#")) {
        out.line(variable + ".setBackgroundColor(" + colorValueExpression(value) + ");");
      } else {
        out.line(variable + ".setBackground(" + drawableValueExpression(value) + ");");
      }
    }
    if (attrs.containsKey("backgroundTint")) {
      out.line(
          variable
              + ".setBackgroundTintList("
              + colorStateListExpression(attrs.get("backgroundTint"))
              + ");");
    }
    if (attrs.containsKey("foreground")) {
      out.line(
          "if (Build.VERSION.SDK_INT >= 23) "
              + variable
              + ".setForeground("
              + foregroundExpression(attrs.get("foreground"))
              + ");");
    }
    if (attrs.containsKey("visibility")) {
      out.line(
          variable
              + ".setVisibility(View."
              + attrs.get("visibility").toUpperCase(Locale.ROOT)
              + ");");
    }
    emitBooleanSetter(attrs, variable, "clickable", "setClickable");
    emitBooleanSetter(attrs, variable, "longClickable", "setLongClickable");
    emitBooleanSetter(attrs, variable, "focusable", "setFocusable");
    emitBooleanSetter(attrs, variable, "focusableInTouchMode", "setFocusableInTouchMode");
    emitBooleanSetter(attrs, variable, "saveEnabled", "setSaveEnabled");
    emitBooleanSetter(attrs, variable, "keepScreenOn", "setKeepScreenOn");
    emitBooleanSetter(attrs, variable, "fitsSystemWindows", "setFitsSystemWindows");
    emitBooleanSetter(attrs, variable, "soundEffectsEnabled", "setSoundEffectsEnabled");
    emitBooleanSetter(attrs, variable, "hapticFeedbackEnabled", "setHapticFeedbackEnabled");
    emitBooleanSetter(attrs, variable, "duplicateParentState", "setDuplicateParentStateEnabled");
    emitBooleanSetter(attrs, variable, "filterTouchesWhenObscured", "setFilterTouchesWhenObscured");
    emitBooleanSetter(attrs, variable, "isScrollContainer", "setScrollContainer");
    emitBooleanSetter(attrs, variable, "clipToOutline", "setClipToOutline");
    if (attrs.containsKey("contentDescription")) {
      out.line(
          variable
              + ".setContentDescription("
              + stringExpression(attrs.get("contentDescription"))
              + ");");
    }
    if (attrs.containsKey("tag")) {
      out.line(variable + ".setTag(" + stringExpression(attrs.get("tag")) + ");");
    }
    if (attrs.containsKey("tooltipText")) {
      out.line(
          "if (Build.VERSION.SDK_INT >= 26) "
              + variable
              + ".setTooltipText("
              + stringExpression(attrs.get("tooltipText"))
              + ");");
    }
    if (attrs.containsKey("transitionName")) {
      out.line(
          variable + ".setTransitionName(" + stringExpression(attrs.get("transitionName")) + ");");
    }
    emitFloatSetter(attrs, variable, "alpha", "setAlpha");
    emitFloatSetter(attrs, variable, "rotation", "setRotation");
    emitFloatSetter(attrs, variable, "rotationX", "setRotationX");
    emitFloatSetter(attrs, variable, "rotationY", "setRotationY");
    emitFloatSetter(attrs, variable, "scaleX", "setScaleX");
    emitFloatSetter(attrs, variable, "scaleY", "setScaleY");
    emitDimensionSetter(attrs, variable, "elevation", "setElevation");
    emitDimensionSetter(attrs, variable, "translationX", "setTranslationX");
    emitDimensionSetter(attrs, variable, "translationY", "setTranslationY");
    emitDimensionSetter(attrs, variable, "translationZ", "setTranslationZ");
    if (attrs.containsKey("minWidth")) {
      out.line(variable + ".setMinimumWidth(" + roundedDimension(attrs.get("minWidth")) + ");");
      if (text) out.line(variable + ".setMinWidth(" + roundedDimension(attrs.get("minWidth")) + ");");
    }
    if (attrs.containsKey("minHeight")) {
      out.line(variable + ".setMinimumHeight(" + roundedDimension(attrs.get("minHeight")) + ");");
      if (text) {
        out.line(variable + ".setMinHeight(" + roundedDimension(attrs.get("minHeight")) + ");");
      }
    }
    if (attrs.containsKey("layoutDirection")) {
      out.line(
          variable
              + ".setLayoutDirection(View.LAYOUT_DIRECTION_"
              + constantName(attrs.get("layoutDirection"))
              + ");");
    }
    if (attrs.containsKey("textAlignment")) {
      out.line(
          variable
              + ".setTextAlignment(View.TEXT_ALIGNMENT_"
              + constantName(attrs.get("textAlignment"))
              + ");");
    }
    if (attrs.containsKey("overScrollMode")) {
      out.line(
          variable
              + ".setOverScrollMode(View.OVER_SCROLL_"
              + constantName(attrs.get("overScrollMode"))
              + ");");
    }
    if (attrs.containsKey("scrollbars")) {
      String scrollbars = attrs.get("scrollbars");
      out.line(
          variable + ".setHorizontalScrollBarEnabled(" + scrollbars.contains("horizontal") + ");");
      out.line(variable + ".setVerticalScrollBarEnabled(" + scrollbars.contains("vertical") + ");");
    }
    if (attrs.containsKey("importantForAccessibility")) {
      out.line(
          variable
              + ".setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_"
              + constantName(attrs.get("importantForAccessibility"))
              + ");");
    }
    if (attrs.containsKey("accessibilityLiveRegion")) {
      out.line(
          variable
              + ".setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_"
              + constantName(attrs.get("accessibilityLiveRegion"))
              + ");");
    }
    if (attrs.containsKey("accessibilityHeading")) {
      out.line(
          "if (Build.VERSION.SDK_INT >= 28) "
              + variable
              + ".setAccessibilityHeading("
              + booleanExpression(attrs.get("accessibilityHeading"))
              + ");");
    }
    if (attrs.containsKey("screenReaderFocusable")) {
      out.line(
          "if (Build.VERSION.SDK_INT >= 28) "
              + variable
              + ".setScreenReaderFocusable("
              + booleanExpression(attrs.get("screenReaderFocusable"))
              + ");");
    }
  }

  /**
   * Mirrors View's XML constructor: {@code padding} beats the individual absolute sides, sides
   * that are not declared keep the padding already present (widget default or background), and
   * {@code paddingStart/End} override the horizontal sides after layout direction resolution.
   */
  private void emitPadding(Map<String, String> attrs, String variable) {
    String all = attrs.get("padding");
    boolean absolute =
        all != null
            || attrs.containsKey("paddingLeft")
            || attrs.containsKey("paddingTop")
            || attrs.containsKey("paddingRight")
            || attrs.containsKey("paddingBottom");
    if (absolute) {
      out.line(
          variable
              + ".setPadding("
              + paddingSide(attrs, all, "paddingLeft", variable + ".getPaddingLeft()")
              + ", "
              + paddingSide(attrs, all, "paddingTop", variable + ".getPaddingTop()")
              + ", "
              + paddingSide(attrs, all, "paddingRight", variable + ".getPaddingRight()")
              + ", "
              + paddingSide(attrs, all, "paddingBottom", variable + ".getPaddingBottom()")
              + ");");
    }
    if (attrs.containsKey("paddingStart") || attrs.containsKey("paddingEnd")) {
      out.line(
          variable
              + ".setPaddingRelative("
              + paddingSide(attrs, null, "paddingStart", variable + ".getPaddingStart()")
              + ", "
              + variable
              + ".getPaddingTop(), "
              + paddingSide(attrs, null, "paddingEnd", variable + ".getPaddingEnd()")
              + ", "
              + variable
              + ".getPaddingBottom());");
    }
  }

  private String paddingSide(
      Map<String, String> attrs, String all, String side, String currentExpression) {
    if (all != null) return roundedDimension(all);
    String value = attrs.get(side);
    return value == null ? currentExpression : roundedDimension(value);
  }

  /**
   * Mirrors MarginLayoutParams(Context, AttributeSet): a non-negative {@code layout_margin} beats
   * every individual margin including start/end, a negative one is ignored, and undeclared
   * absolute sides are 0.
   */
  private void emitMargins(LayoutNode node, String params) {
    Map<String, String> attrs = node.attributes;
    String all = attrs.get("layout_margin");
    if (all == null) {
      emitIndividualMargins(attrs, params);
      return;
    }
    if (!all.startsWith("@") && !isFrameworkThemeAttribute(all)) {
      if (parseDimension(null, all).value.startsWith("-")) {
        emitIndividualMargins(attrs, params);
      } else {
        emitUniformMargins(params, roundedDimension(all));
      }
      return;
    }
    String margin = params + "Margin";
    out.line("int " + margin + " = " + roundedDimension(all) + ";");
    out.open("if (" + margin + " >= 0)");
    emitUniformMargins(params, margin);
    if (hasIndividualMargins(attrs)) {
      out.closeWith(" else {");
      out.indent();
      emitIndividualMargins(attrs, params);
    }
    out.close();
  }

  private void emitUniformMargins(String params, String margin) {
    out.line(
        params + ".setMargins(" + margin + ", " + margin + ", " + margin + ", " + margin + ");");
  }

  private static boolean hasIndividualMargins(Map<String, String> attrs) {
    for (String side : INDIVIDUAL_MARGINS) {
      if (attrs.containsKey(side)) return true;
    }
    return false;
  }

  private void emitIndividualMargins(Map<String, String> attrs, String params) {
    if (attrs.containsKey("layout_marginLeft")
        || attrs.containsKey("layout_marginTop")
        || attrs.containsKey("layout_marginRight")
        || attrs.containsKey("layout_marginBottom")) {
      out.line(
          params
              + ".setMargins("
              + roundedDimension(attrs.getOrDefault("layout_marginLeft", "0px"))
              + ", "
              + roundedDimension(attrs.getOrDefault("layout_marginTop", "0px"))
              + ", "
              + roundedDimension(attrs.getOrDefault("layout_marginRight", "0px"))
              + ", "
              + roundedDimension(attrs.getOrDefault("layout_marginBottom", "0px"))
              + ");");
    }
    if (attrs.containsKey("layout_marginStart")) {
      out.line(
          params + ".setMarginStart(" + roundedDimension(attrs.get("layout_marginStart")) + ");");
    }
    if (attrs.containsKey("layout_marginEnd")) {
      out.line(params + ".setMarginEnd(" + roundedDimension(attrs.get("layout_marginEnd")) + ");");
    }
  }

  private static final String[] INDIVIDUAL_MARGINS = {
    "layout_marginLeft",
    "layout_marginTop",
    "layout_marginRight",
    "layout_marginBottom",
    "layout_marginStart",
    "layout_marginEnd"
  };

  private String constructorExpression(LayoutNode node) {
    if (node.customView == null) {
      return "new " + node.javaType + "(context)";
    }
    String constructor = node.customView.constructor();
    if ("CONTEXT".equals(constructor)) return "new " + node.javaType + "(context)";
    if ("CONTEXT_ATTRS".equals(constructor)) return "new " + node.javaType + "(context, null)";
    if ("CONTEXT_ATTRS_DEF_STYLE".equals(constructor))
      return "new " + node.javaType + "(context, null, 0)";
    throw new IllegalStateException("Unhandled X2C compiler case: " + constructor);
  }

  private String customAttributeExpression(CustomAttributeValue attribute) {
    String type = attribute.spec.type();
    if ("STRING".equals(type)) return stringExpression(attribute.value);
    if ("COLOR".equals(type)) return colorValueExpression(attribute.value);
    if ("DIMENSION".equals(type)) return dimensionValueExpression(attribute.value);
    if ("DIMENSION_INT".equals(type)) return roundedDimension(attribute.value);
    if ("BOOLEAN".equals(type)) return booleanExpression(attribute.value);
    if ("INTEGER".equals(type)) return integerExpression(attribute.value);
    if ("FLOAT".equals(type)) return floatLiteral(floatValue(attribute.value));
    if ("GRAVITY".equals(type)) return gravityExpression(attribute.value);
    if ("DRAWABLE".equals(type)) {
      return drawableValueExpression(attribute.value);
    }
    if ("IMAGE_ASSET".equals(type)) {
      String name = referenceName(attribute.value, "drawable");
      if (pluginMode) {
        return "X2cImages.get(" + javaString(name) + ")";
      }
      // A dual-mode custom View may overload the same setter with ImageAsset for plugins
      // and Drawable for a normal AAR. Normal mode must never synthesize CDN metadata for a
      // bitmap that remains owned by the host resource table.
      return drawableExpression(name);
    }
    throw new IllegalStateException("Unhandled X2C compiler case: " + type);
  }

  private void emitBooleanSetter(
      Map<String, String> attrs, String variable, String attribute, String setter) {
    if (attrs.containsKey(attribute)) {
      out.line(variable + "." + setter + "(" + booleanExpression(attrs.get(attribute)) + ");");
    }
  }

  private void emitFloatSetter(
      Map<String, String> attrs, String variable, String attribute, String setter) {
    if (attrs.containsKey(attribute)) {
      out.line(
          variable + "." + setter + "(" + floatLiteral(floatValue(attrs.get(attribute))) + ");");
    }
  }

  private void emitDimensionSetter(
      Map<String, String> attrs, String variable, String attribute, String setter) {
    if (attrs.containsKey(attribute)) {
      out.line(
          variable + "." + setter + "(" + dimensionValueExpression(attrs.get(attribute)) + ");");
    }
  }

  private String roundedDimension(String value) {
    return "px(" + dimensionValueExpression(value) + ")";
  }

  /** Runtime theme lookup for {@code ?android:attr/name}; {@code kind} is an X2cThemeAttributes method. */
  private String themeExpression(String kind, String value) {
    String name = frameworkThemeAttributeName(null, value);
    return "dev.x2c.runtime.X2cThemeAttributes." + kind + "(context, android.R.attr." + name
        + ", " + javaString(name) + ")";
  }

  /** {@code @drawable/name} or a framework theme drawable attribute. */
  private String drawableValueExpression(String value) {
    if (isFrameworkThemeAttribute(value)) return themeExpression("drawable", value);
    return drawableExpression(referenceName(value, "drawable"));
  }

  private String dimensionValueExpression(String value) {
    if (isFrameworkThemeAttribute(value)) return themeExpression("dimension", value);
    if (value.startsWith("@dimen/")) {
      return dimenReference(value);
    }
    Dimension dimen = parseDimension(null, value);
    if (dimen.unit.equals("px")) {
      return floatLiteral(dimen.value);
    }
    return "TypedValue.applyDimension("
        + typedValueUnit(dimen.unit)
        + ", "
        + floatLiteral(dimen.value)
        + ", context.getResources().getDisplayMetrics())";
  }

  private String sizeExpression(String value) {
    if (value.equals("match_parent") || value.equals("fill_parent")) {
      return "ViewGroup.LayoutParams.MATCH_PARENT";
    }
    if (value.equals("wrap_content")) {
      return "ViewGroup.LayoutParams.WRAP_CONTENT";
    }
    return roundedDimension(value);
  }

  private String stringExpression(String value) {
    if (isFrameworkThemeAttribute(value)) return themeExpression("text", value);
    if (value.startsWith("@string/")) {
      return lookup("getString", referenceName(value, "string"));
    }
    return javaString(value);
  }

  /** Host strings may carry styled text, which only a CharSequence keeps. */
  private String textExpression(String value) {
    return !pluginMode && value.startsWith("@string/")
        ? lookup("getText", referenceName(value, "string")) : stringExpression(value);
  }

  /**
   * Plugin values are generated constants behind the module provider. In normal mode they stay in
   * the host resource table and are read with the inflating Context, so host overrides, locale,
   * night mode and theme apply exactly as they do for LayoutInflater.
   */
  private String lookup(String method, String name) {
    return (pluginMode ? "X2cModule.provider()." : "X2cModule.values(context).")
        + method + "(" + javaString(name) + ")";
  }

  private String contextLookup(String method, String name) {
    return (pluginMode ? "X2cModule.provider()." : "X2cModule.values(context).")
        + method + "(context, " + javaString(name) + ")";
  }

  private String colorValueExpression(String value) {
    if (isFrameworkThemeAttribute(value)) return themeExpression("color", value);
    if (value.startsWith("@color/")) {
      return lookup("getColor", referenceName(value, "color"));
    }
    return String.format(Locale.ROOT, "0x%08X", parseColor(null, value));
  }

  private String colorStateListExpression(String value) {
    if (isFrameworkThemeAttribute(value)) return themeExpression("colorStateList", value);
    if (value.startsWith("@color/")) {
      return lookup("getColorStateList", referenceName(value, "color"));
    }
    return "ColorStateList.valueOf(" + colorValueExpression(value) + ")";
  }

  private String foregroundExpression(String value) {
    if (value.startsWith("@drawable/") || isFrameworkThemeAttribute(value)) {
      return drawableValueExpression(value);
    }
    return "new ColorDrawable(" + colorValueExpression(value) + ")";
  }

  private String booleanExpression(String value) {
    if (isFrameworkThemeAttribute(value)) return themeExpression("bool", value);
    if (value.startsWith("@bool/")) {
      return lookup("getBoolean", referenceName(value, "bool"));
    }
    return value;
  }

  private String integerExpression(String value) {
    if (isFrameworkThemeAttribute(value)) return themeExpression("integer", value);
    if (value.startsWith("@integer/")) {
      return lookup("getInteger", referenceName(value, "integer"));
    }
    return integerLiteral(value);
  }

  private String floatExpression(String value) {
    return floatLiteral(floatValue(value));
  }

  private String textStyleExpression(String value) {
    if (value.equals("normal")) {
      return "Typeface.NORMAL";
    }
    return Arrays.stream(value.split("\\|"))
        .map(part -> "Typeface." + part.toUpperCase(Locale.ROOT))
        .reduce((left, right) -> left + " | " + right)
        .orElse("Typeface.NORMAL");
  }

  private String integerFlagsExpression(String value, boolean inputType) {
    if (value.startsWith("@integer/")) {
      return integerExpression(value);
    }
    try {
      return String.valueOf(value.startsWith("0x") || value.startsWith("0X")
          ? Integer.decode(value) : Integer.valueOf(value));
    } catch (NumberFormatException ignored) {
      // Named flags are converted below.
    }
    return Arrays.stream(value.split("\\|"))
        .map(part -> inputType ? inputTypeConstant(part) : imeOptionConstant(part))
        .reduce((left, right) -> left + " | " + right)
        .orElse("0");
  }

  /** Values match frameworks/base attrs.xml: every flag name also carries its class bits. */
  private String inputTypeConstant(String value) {
    if ("none".equals(value)) return "InputType.TYPE_NULL";
    if ("text".equals(value)) return "InputType.TYPE_CLASS_TEXT";
    if ("textCapCharacters".equals(value))
      return "InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS";
    if ("textCapWords".equals(value))
      return "InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS";
    if ("textCapSentences".equals(value))
      return "InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES";
    if ("textAutoCorrect".equals(value))
      return "InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_AUTO_CORRECT";
    if ("textAutoComplete".equals(value))
      return "InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_AUTO_COMPLETE";
    if ("textMultiLine".equals(value))
      return "InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE";
    if ("textImeMultiLine".equals(value))
      return "InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_IME_MULTI_LINE";
    if ("textNoSuggestions".equals(value))
      return "InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS";
    if ("textUri".equals(value))
      return "InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI";
    if ("textEmailAddress".equals(value))
      return "InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS";
    if ("textEmailSubject".equals(value))
      return "InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_SUBJECT";
    if ("textShortMessage".equals(value))
      return "InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE";
    if ("textLongMessage".equals(value))
      return "InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_LONG_MESSAGE";
    if ("textPersonName".equals(value))
      return "InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PERSON_NAME";
    if ("textPostalAddress".equals(value))
      return "InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_POSTAL_ADDRESS";
    if ("textPassword".equals(value))
      return "InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD";
    if ("textVisiblePassword".equals(value))
      return "InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD";
    if ("textWebEditText".equals(value))
      return "InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT";
    if ("textFilter".equals(value))
      return "InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_FILTER";
    if ("textPhonetic".equals(value))
      return "InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PHONETIC";
    if ("textWebEmailAddress".equals(value))
      return "InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS";
    if ("textWebPassword".equals(value))
      return "InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD";
    if ("number".equals(value)) return "InputType.TYPE_CLASS_NUMBER";
    if ("numberSigned".equals(value))
      return "InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_SIGNED";
    if ("numberDecimal".equals(value))
      return "InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL";
    if ("numberPassword".equals(value))
      return "InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD";
    if ("phone".equals(value)) return "InputType.TYPE_CLASS_PHONE";
    if ("datetime".equals(value)) return "InputType.TYPE_CLASS_DATETIME";
    if ("date".equals(value))
      return "InputType.TYPE_CLASS_DATETIME | InputType.TYPE_DATETIME_VARIATION_DATE";
    if ("time".equals(value))
      return "InputType.TYPE_CLASS_DATETIME | InputType.TYPE_DATETIME_VARIATION_TIME";
    throw new IllegalStateException("Unhandled X2C compiler case: " + value);
  }

  private String imeOptionConstant(String value) {
    if ("normal".equals(value)) return "EditorInfo.IME_NULL";
    if ("actionUnspecified".equals(value)) return "EditorInfo.IME_ACTION_UNSPECIFIED";
    if ("actionNone".equals(value)) return "EditorInfo.IME_ACTION_NONE";
    if ("actionGo".equals(value)) return "EditorInfo.IME_ACTION_GO";
    if ("actionSearch".equals(value)) return "EditorInfo.IME_ACTION_SEARCH";
    if ("actionSend".equals(value)) return "EditorInfo.IME_ACTION_SEND";
    if ("actionNext".equals(value)) return "EditorInfo.IME_ACTION_NEXT";
    if ("actionDone".equals(value)) return "EditorInfo.IME_ACTION_DONE";
    if ("actionPrevious".equals(value)) return "EditorInfo.IME_ACTION_PREVIOUS";
    if ("flagNoFullscreen".equals(value)) return "EditorInfo.IME_FLAG_NO_FULLSCREEN";
    if ("flagNavigatePrevious".equals(value)) return "EditorInfo.IME_FLAG_NAVIGATE_PREVIOUS";
    if ("flagNavigateNext".equals(value)) return "EditorInfo.IME_FLAG_NAVIGATE_NEXT";
    if ("flagNoExtractUi".equals(value)) return "EditorInfo.IME_FLAG_NO_EXTRACT_UI";
    if ("flagNoAccessoryAction".equals(value)) return "EditorInfo.IME_FLAG_NO_ACCESSORY_ACTION";
    if ("flagNoEnterAction".equals(value)) return "EditorInfo.IME_FLAG_NO_ENTER_ACTION";
    if ("flagForceAscii".equals(value)) return "EditorInfo.IME_FLAG_FORCE_ASCII";
    throw new IllegalStateException("Unhandled X2C compiler case: " + value);
  }

  private String dimenReference(String value) {
    return contextLookup("getDimension", referenceName(value, "dimen"));
  }

  private String drawableExpression(String name) {
    return contextLookup("getDrawable", name);
  }

  private String optionalCompoundDrawable(String value) {
    if (value == null) return "null";
    return drawableValueExpression(value);
  }

  private String idExpression(String value) {
    IdReference id = parseIdReference(null, value);
    return id.kind == IdKind.ANDROID
        ? "android.R.id." + javaName(id.name)
        : pluginMode
            ? "R2.id." + javaName(id.name)
            : "X2cModule.identifier(\"id\", " + javaString(id.name) + ")";
  }

  private static String constantName(String value) {
    return value.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toUpperCase(Locale.ROOT);
  }
}
