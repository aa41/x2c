package dev.x2c.plugin.compiler;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/** Rewrites Activity inheritance plus final-API call sites that Java dispatch cannot override. */
final class ActivityBytecodeRewriter {
    private static final String ACTIVITY = "android/app/Activity";
    private static final String PLUGIN_ACTIVITY = "dev/x2c/plugin/runtime/PluginActivity";
    private static final String SHARED_PLUGIN_ACTIVITY =
            "dev/x2c/plugin/base/BasePluginActivity";
    private static final String ACTIVITY_API_BRIDGE =
            "dev/x2c/plugin/runtime/ActivityApiBridge";
    private static final String ACTIVITY_DESCRIPTOR = "Landroid/app/Activity;";
    private static final String SERVICE = "android/app/Service";
    private static final String PLUGIN_SERVICE = "dev/x2c/plugin/runtime/PluginService";
    private static final String RECEIVER = "android/content/BroadcastReceiver";
    private static final String PLUGIN_RECEIVER = "dev/x2c/plugin/runtime/PluginReceiver";
    private static final String PROVIDER = "android/content/ContentProvider";
    private static final Map<String, String> FINAL_API_BRIDGES = bridges();
    private static final Map<String, String> SERVICE_API_BRIDGES = serviceBridges();
    private static final Map<String, String> RECEIVER_API_BRIDGES = receiverBridges();
    private static final Set<String> UNSUPPORTED_FINAL_APIS = unsupportedFinalApis();
    private static final Set<String> UNSUPPORTED_PROVIDER_IDENTITY_APIS =
            unsupportedProviderIdentityApis();

    private ActivityBytecodeRewriter() {}

    /** Plugin-payload class shapes used to resolve which class implements an invoked method. */
    static final class ClassShapes {
        private final Map<String, String> superNames;
        private final Map<String, Set<String>> instanceMethods;

        ClassShapes(Map<String, String> superNames, Map<String, Set<String>> instanceMethods) {
            this.superNames = superNames;
            this.instanceMethods = instanceMethods;
        }

        /** True when a payload class from {@code owner} upwards declares {@code signature}. */
        boolean declaredInPayload(String owner, String signature) {
            String current = owner;
            Set<String> visited = new HashSet<String>();
            while (current != null && visited.add(current)) {
                Set<String> methods = instanceMethods.get(current);
                if (methods == null) return false;
                if (methods.contains(signature)) return true;
                current = superNames.get(current);
            }
            return false;
        }

        static ClassShapes empty() {
            return new ClassShapes(
                    Collections.<String, String>emptyMap(),
                    Collections.<String, Set<String>>emptyMap());
        }
    }

    static byte[] rewrite(
            byte[] input,
            String replacementSuper,
            Set<String> activityHierarchy,
            Set<String> serviceHierarchy,
            Set<String> receiverHierarchy,
            Set<String> providerHierarchy) {
        return rewrite(input, replacementSuper, activityHierarchy, serviceHierarchy,
                receiverHierarchy, providerHierarchy, null, ClassShapes.empty());
    }

    static byte[] rewrite(
            byte[] input,
            String replacementSuper,
            final Set<String> activityHierarchy,
            Set<String> serviceHierarchy,
            Set<String> receiverHierarchy,
            Set<String> providerHierarchy,
            final ActivityApiPolicy activityPolicy,
            final ClassShapes shapes) {
        ClassReader reader = new ClassReader(input);
        ClassWriter writer = new ClassWriter(reader, 0);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            private String className;
            private String originalSuper;
            private boolean interfaceClass;
            private int classVersion;
            /** Synthetic per-class Activity API helpers, keyed by kind + signature. */
            private final Map<String, String> activityHelpers =
                    new LinkedHashMap<String, String>();

            @Override public void visit(
                    int version, int access, String name, String signature,
                    String superName, String[] interfaces) {
                className = name;
                originalSuper = superName;
                classVersion = version;
                interfaceClass = (access & Opcodes.ACC_INTERFACE) != 0;
                super.visit(version, access, name, signature,
                        replacementSuper == null ? superName : replacementSuper, interfaces);
            }

            @Override public void visitEnd() {
                for (Map.Entry<String, String> helper : activityHelpers.entrySet()) {
                    emitActivityHelper(helper.getKey(), helper.getValue());
                }
                super.visitEnd();
            }

            /**
             * {@code static R helper(Activity receiver, args...)} that resolves the real receiver
             * through ActivityApiBridge and invokes the Activity API on it.
             */
            private void emitActivityHelper(String key, String helperName) {
                boolean redirect = key.startsWith("redirect:");
                String signature = key.substring(key.indexOf(':') + 1);
                int split = signature.indexOf('(');
                String apiName = signature.substring(0, split);
                String apiDescriptor = signature.substring(split);
                int access = Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC
                        | (interfaceClass ? Opcodes.ACC_PUBLIC : Opcodes.ACC_PRIVATE);
                MethodVisitor method = super.visitMethod(
                        access, helperName, prependActivityReceiver(apiDescriptor), null, null);
                method.visitCode();
                method.visitVarInsn(Opcodes.ALOAD, 0);
                if (redirect) {
                    method.visitMethodInsn(Opcodes.INVOKESTATIC, ACTIVITY_API_BRIDGE,
                            "redirectTarget",
                            "(" + ACTIVITY_DESCRIPTOR + ")" + ACTIVITY_DESCRIPTOR, false);
                } else {
                    method.visitLdcInsn(signature);
                    method.visitMethodInsn(Opcodes.INVOKESTATIC, ACTIVITY_API_BRIDGE,
                            "requireFrameworkActivity",
                            "(" + ACTIVITY_DESCRIPTOR + "Ljava/lang/String;)"
                                    + ACTIVITY_DESCRIPTOR, false);
                }
                int local = 1;
                for (Type argument : Type.getArgumentTypes(apiDescriptor)) {
                    method.visitVarInsn(argument.getOpcode(Opcodes.ILOAD), local);
                    local += argument.getSize();
                }
                method.visitMethodInsn(
                        Opcodes.INVOKEVIRTUAL, ACTIVITY, apiName, apiDescriptor, false);
                Type returnType = Type.getReturnType(apiDescriptor);
                method.visitInsn(returnType.getOpcode(Opcodes.IRETURN));
                method.visitMaxs(Math.max(Math.max(local, returnType.getSize()), 2), local);
                method.visitEnd();
            }

            /** Rewrites one Activity API call into a guarded or redirected static helper. */
            private Call activityHelperCall(
                    boolean redirect, String name, String descriptor) {
                if (interfaceClass && classVersion < Opcodes.V1_8) {
                    throw new IllegalStateException("Activity API call in pre-Java-8 interface "
                            + className.replace('/', '.') + " cannot be rewritten: "
                            + name + descriptor);
                }
                String key = (redirect ? "redirect:" : "guard:") + name + descriptor;
                String helper = activityHelpers.get(key);
                if (helper == null) {
                    helper = "x2c$activity$" + (redirect ? "redirect$" : "guard$")
                            + activityHelpers.size();
                    activityHelpers.put(key, helper);
                }
                return new Call(Opcodes.INVOKESTATIC, className, helper,
                        prependActivityReceiver(descriptor), interfaceClass);
            }

            /**
             * Enforces the Activity API proxy table. Returns null when the call needs no change.
             * Plugin-typed receivers fail the build for unsupported APIs; framework-typed
             * {@code Activity} receivers in helpers get a runtime guard because the receiver may
             * legitimately be a host Activity or {@code getContainerActivity()}.
             */
            private Call checkActivityApi(
                    int opcode, String owner, String name, String descriptor) {
                if (activityPolicy == null || "<init>".equals(name)
                        || (opcode != Opcodes.INVOKEVIRTUAL && opcode != Opcodes.INVOKESPECIAL)) {
                    return null;
                }
                boolean pluginReceiver = activityHierarchy.contains(owner)
                        || PLUGIN_ACTIVITY.equals(owner)
                        || SHARED_PLUGIN_ACTIVITY.equals(owner)
                        || (ACTIVITY.equals(owner) && opcode == Opcodes.INVOKESPECIAL);
                boolean frameworkReceiver = ACTIVITY.equals(owner)
                        && opcode == Opcodes.INVOKEVIRTUAL;
                if (!pluginReceiver && !frameworkReceiver) return null;
                String signature = name + descriptor;
                if (pluginReceiver && shapes.declaredInPayload(owner, signature)) return null;
                ActivityApiPolicy.ActivityMethod method = activityPolicy.activityMethod(signature);
                if (method == null || activityPolicy.isOverriddenByRuntime(signature)) return null;
                if (activityPolicy.kind(signature) == ActivityApiPolicy.Kind.REDIRECT) {
                    return activityHelperCall(true, name, descriptor);
                }
                if (pluginReceiver || !method.isPublic) {
                    throw new IllegalStateException(activityPolicy.unsupportedMessage(
                            signature, className.replace('/', '.')));
                }
                return activityHelperCall(false, name, descriptor);
            }

            @Override public MethodVisitor visitMethod(
                    int access, String methodName, String methodDescriptor, String signature,
                    String[] exceptions) {
                MethodVisitor delegate = super.visitMethod(
                        access, methodName, methodDescriptor, signature, exceptions);
                return new MethodVisitor(Opcodes.ASM9, delegate) {
                    @Override public void visitMethodInsn(
                            int opcode, String owner, String name, String descriptor,
                            boolean isInterface) {
                        Call call = resolve(opcode, owner, name, descriptor, isInterface);
                        super.visitMethodInsn(
                                call.opcode, call.owner, call.name, call.descriptor,
                                call.isInterface);
                    }

                    /**
                     * Method references ({@code this::getApplication}, {@code resolver::query},
                     * Kotlin function references) reach the API through a MethodHandle in the
                     * LambdaMetafactory bootstrap arguments instead of an invoke instruction.
                     * They get the same bridge or fail-closed treatment as direct calls.
                     */
                    @Override public void visitInvokeDynamicInsn(
                            String name, String descriptor, Handle bootstrap,
                            Object... bootstrapArguments) {
                        Object[] rewritten = bootstrapArguments.clone();
                        for (int index = 0; index < rewritten.length; index++) {
                            if (rewritten[index] instanceof Handle) {
                                rewritten[index] = rewriteHandle((Handle) rewritten[index]);
                            }
                        }
                        super.visitInvokeDynamicInsn(name, descriptor, bootstrap, rewritten);
                    }

                    @Override public void visitLdcInsn(Object value) {
                        super.visitLdcInsn(
                                value instanceof Handle ? rewriteHandle((Handle) value) : value);
                    }

                    private Handle rewriteHandle(Handle handle) {
                        int opcode = invokeOpcode(handle.getTag());
                        if (opcode < 0) return handle;
                        Call call = resolve(
                                opcode, handle.getOwner(), handle.getName(), handle.getDesc(),
                                handle.isInterface());
                        if (call.opcode == opcode && call.owner.equals(handle.getOwner())
                                && call.name.equals(handle.getName())
                                && call.descriptor.equals(handle.getDesc())) {
                            return handle;
                        }
                        return new Handle(
                                handleTag(call.opcode), call.owner, call.name, call.descriptor,
                                call.isInterface);
                    }

                    private Call resolve(
                            int opcode, String owner, String name, String descriptor,
                            boolean isInterface) {
                        String bridge = FINAL_API_BRIDGES.get(name + descriptor);
                        boolean possiblePluginActivityReceiver = ACTIVITY.equals(owner)
                                || activityHierarchy.contains(owner)
                                || PLUGIN_ACTIVITY.equals(owner)
                                || SHARED_PLUGIN_ACTIVITY.equals(owner);
                        if (bridge != null && possiblePluginActivityReceiver) {
                            return new Call(
                                    Opcodes.INVOKESTATIC,
                                    ACTIVITY_API_BRIDGE,
                                    bridge,
                                    prependActivityReceiver(descriptor),
                                    false);
                        }
                        if (possiblePluginActivityReceiver
                                && UNSUPPORTED_FINAL_APIS.contains(name + descriptor)) {
                            throw new IllegalStateException(
                                    "Unsupported final Activity API in plugin bytecode: "
                                            + name + descriptor
                                            + ". Use getContainerActivity() explicitly or a supported bridge.");
                        }
                        Call activityCall = checkActivityApi(opcode, owner, name, descriptor);
                        if (activityCall != null) return activityCall;
                        String serviceBridge = SERVICE_API_BRIDGES.get(name + descriptor);
                        boolean currentService = serviceHierarchy.contains(className);
                        boolean knownPluginService = serviceHierarchy.contains(owner)
                                || (currentService && SERVICE.equals(owner));
                        boolean ambiguousFrameworkServiceReceiver = SERVICE.equals(owner)
                                && !currentService;
                        if (serviceBridge != null && ambiguousFrameworkServiceReceiver) {
                            throw new IllegalStateException(
                                    "Ambiguous Service API receiver in plugin bytecode: "
                                            + name + descriptor + " from "
                                            + className.replace('/', '.')
                                            + ". Use a concrete plugin Service/BaseService type.");
                        }
                        if (serviceBridge != null && knownPluginService) {
                            return new Call(
                                    Opcodes.INVOKEVIRTUAL, PLUGIN_SERVICE,
                                    serviceBridge, descriptor, false);
                        }
                        String receiverBridge = RECEIVER_API_BRIDGES.get(name + descriptor);
                        boolean currentReceiver = receiverHierarchy.contains(className);
                        boolean knownPluginReceiverComponent = receiverHierarchy.contains(owner)
                                || (currentReceiver && RECEIVER.equals(owner));
                        boolean ambiguousFrameworkReceiver = RECEIVER.equals(owner)
                                && !currentReceiver;
                        if (receiverBridge != null && ambiguousFrameworkReceiver) {
                            throw new IllegalStateException(
                                    "Ambiguous BroadcastReceiver API receiver in plugin bytecode: "
                                            + name + descriptor + " from "
                                            + className.replace('/', '.')
                                            + ". Use a concrete transformed Receiver type.");
                        }
                        if (receiverBridge != null && knownPluginReceiverComponent) {
                            return new Call(
                                    Opcodes.INVOKEVIRTUAL, PLUGIN_RECEIVER,
                                    receiverBridge, descriptor, false);
                        }
                        boolean currentProvider = providerHierarchy.contains(className);
                        boolean knownPluginProvider = providerHierarchy.contains(owner)
                                || (currentProvider && PROVIDER.equals(owner));
                        boolean ambiguousFrameworkProvider = PROVIDER.equals(owner)
                                && !currentProvider;
                        if (ambiguousFrameworkProvider
                                && UNSUPPORTED_PROVIDER_IDENTITY_APIS.contains(name + descriptor)) {
                            throw new IllegalStateException(
                                    "Ambiguous ContentProvider caller-identity API receiver: "
                                            + name + descriptor + " from "
                                            + className.replace('/', '.'));
                        }
                        if (knownPluginProvider
                                && UNSUPPORTED_PROVIDER_IDENTITY_APIS.contains(name + descriptor)) {
                            throw new IllegalStateException(
                                    "Unsupported ContentProvider caller-identity API in plugin "
                                            + "bytecode: " + name + descriptor
                                            + ". A host proxy cannot safely reproduce its "
                                            + "framework transport identity.");
                        }
                        String resolverDescriptor = ContentResolverCallRewriter.helperDescriptor(
                                opcode, owner, name, descriptor);
                        if (resolverDescriptor != null) {
                            return new Call(
                                    Opcodes.INVOKESTATIC,
                                    ContentResolverCallRewriter.helperOwner(),
                                    name,
                                    resolverDescriptor,
                                    false);
                        }
                        if (replacementSuper != null && opcode == Opcodes.INVOKESPECIAL
                                && originalSuper.equals(owner)) {
                            return new Call(
                                    opcode, replacementSuper, name, descriptor, isInterface);
                        }
                        return new Call(opcode, owner, name, descriptor, isInterface);
                    }
                };
            }
        }, 0);
        return writer.toByteArray();
    }

    /** Invoke opcode equivalent of a method-handle tag, or -1 for field/constructor handles. */
    private static int invokeOpcode(int tag) {
        switch (tag) {
            case Opcodes.H_INVOKEVIRTUAL: return Opcodes.INVOKEVIRTUAL;
            case Opcodes.H_INVOKESTATIC: return Opcodes.INVOKESTATIC;
            case Opcodes.H_INVOKESPECIAL: return Opcodes.INVOKESPECIAL;
            case Opcodes.H_INVOKEINTERFACE: return Opcodes.INVOKEINTERFACE;
            default: return -1;
        }
    }

    private static int handleTag(int opcode) {
        switch (opcode) {
            case Opcodes.INVOKEVIRTUAL: return Opcodes.H_INVOKEVIRTUAL;
            case Opcodes.INVOKESTATIC: return Opcodes.H_INVOKESTATIC;
            case Opcodes.INVOKESPECIAL: return Opcodes.H_INVOKESPECIAL;
            case Opcodes.INVOKEINTERFACE: return Opcodes.H_INVOKEINTERFACE;
            default: throw new IllegalArgumentException("Not an invoke opcode: " + opcode);
        }
    }

    /** One resolved method invocation target. */
    private static final class Call {
        final int opcode;
        final String owner;
        final String name;
        final String descriptor;
        final boolean isInterface;

        Call(int opcode, String owner, String name, String descriptor, boolean isInterface) {
            this.opcode = opcode;
            this.owner = owner;
            this.name = name;
            this.descriptor = descriptor;
            this.isInterface = isInterface;
        }
    }

    private static Map<String, String> bridges() {
        Map<String, String> result = new HashMap<String, String>();
        add(result, "getApplication", "()Landroid/app/Application;", "getApplication");
        add(result, "isChild", "()Z", "isChild");
        add(result, "getParent", "()Landroid/app/Activity;", "getParent");
        add(result, "managedQuery",
                "(Landroid/net/Uri;[Ljava/lang/String;Ljava/lang/String;[Ljava/lang/String;Ljava/lang/String;)Landroid/database/Cursor;",
                "managedQuery");
        add(result, "setResult", "(I)V", "setResult");
        add(result, "setResult", "(ILandroid/content/Intent;)V", "setResult");
        add(result, "requestWindowFeature", "(I)Z", "requestWindowFeature");
        add(result, "getTitle", "()Ljava/lang/CharSequence;", "getTitle");
        add(result, "getTitleColor", "()I", "getTitleColor");
        add(result, "runOnUiThread", "(Ljava/lang/Runnable;)V", "runOnUiThread");
        add(result, "setVolumeControlStream", "(I)V", "setVolumeControlStream");
        add(result, "getVolumeControlStream", "()I", "getVolumeControlStream");
        add(result, "setMediaController", "(Landroid/media/session/MediaController;)V",
                "setMediaController");
        add(result, "getMediaController", "()Landroid/media/session/MediaController;",
                "getMediaController");
        add(result, "requestPermissions", "([Ljava/lang/String;I)V", "requestPermissions");
        add(result, "requireViewById", "(I)Landroid/view/View;", "requireViewById");
        add(result, "setDefaultKeyMode", "(I)V", "setDefaultKeyMode");
        add(result, "setFeatureDrawableResource", "(II)V", "setFeatureDrawableResource");
        add(result, "setFeatureDrawableUri", "(ILandroid/net/Uri;)V", "setFeatureDrawableUri");
        add(result, "setFeatureDrawable", "(ILandroid/graphics/drawable/Drawable;)V",
                "setFeatureDrawable");
        add(result, "setFeatureDrawableAlpha", "(II)V", "setFeatureDrawableAlpha");
        add(result, "setProgressBarVisibility", "(Z)V", "setProgressBarVisibility");
        add(result, "setProgressBarIndeterminateVisibility", "(Z)V",
                "setProgressBarIndeterminateVisibility");
        add(result, "setProgressBarIndeterminate", "(Z)V", "setProgressBarIndeterminate");
        add(result, "setProgress", "(I)V", "setProgress");
        add(result, "setSecondaryProgress", "(I)V", "setSecondaryProgress");
        return Collections.unmodifiableMap(result);
    }

    private static String prependActivityReceiver(String descriptor) {
        return "(Landroid/app/Activity;" + descriptor.substring(1);
    }

    private static Set<String> unsupportedFinalApis() {
        Set<String> result = new HashSet<String>();
        result.add("showDialog(I)V");
        result.add("showDialog(ILandroid/os/Bundle;)Z");
        result.add("dismissDialog(I)V");
        result.add("removeDialog(I)V");
        result.add("dismissKeyboardShortcutsHelper()V");
        result.add("requestShowKeyboardShortcuts()V");
        result.add("getSearchEvent()Landroid/view/SearchEvent;");
        result.add("getSplashScreen()Landroid/window/SplashScreen;");
        result.add("requestOpenInBrowserEducation()V");
        result.add("requestPermissions([Ljava/lang/String;II)V");
        return Collections.unmodifiableSet(result);
    }

    private static Map<String, String> serviceBridges() {
        Map<String, String> result = new HashMap<String, String>();
        add(result, "getApplication", "()Landroid/app/Application;", "getPluginApplication");
        add(result, "stopSelf", "()V", "stopPluginSelf");
        add(result, "stopSelf", "(I)V", "stopPluginSelf");
        add(result, "stopSelfResult", "(I)Z", "stopPluginSelfResult");
        add(result, "startForeground", "(ILandroid/app/Notification;)V",
                "startPluginForeground");
        add(result, "startForeground", "(ILandroid/app/Notification;I)V",
                "startPluginForeground");
        add(result, "stopForeground", "(Z)V", "stopPluginForeground");
        add(result, "stopForeground", "(I)V", "stopPluginForeground");
        return Collections.unmodifiableMap(result);
    }

    private static Map<String, String> receiverBridges() {
        Map<String, String> result = new HashMap<String, String>();
        add(result, "abortBroadcast", "()V", "abortPluginBroadcast");
        add(result, "clearAbortBroadcast", "()V", "clearPluginAbortBroadcast");
        add(result, "getAbortBroadcast", "()Z", "getPluginAbortBroadcast");
        add(result, "getResultCode", "()I", "getPluginResultCode");
        add(result, "getResultData", "()Ljava/lang/String;", "getPluginResultData");
        add(result, "getResultExtras", "(Z)Landroid/os/Bundle;", "getPluginResultExtras");
        add(result, "goAsync", "()Landroid/content/BroadcastReceiver$PendingResult;",
                "goPluginAsync");
        add(result, "isInitialStickyBroadcast", "()Z", "isPluginInitialStickyBroadcast");
        add(result, "isOrderedBroadcast", "()Z", "isPluginOrderedBroadcast");
        add(result, "setResult", "(ILjava/lang/String;Landroid/os/Bundle;)V", "setPluginResult");
        add(result, "setResultCode", "(I)V", "setPluginResultCode");
        add(result, "setResultData", "(Ljava/lang/String;)V", "setPluginResultData");
        add(result, "setResultExtras", "(Landroid/os/Bundle;)V", "setPluginResultExtras");
        return Collections.unmodifiableMap(result);
    }

    private static Set<String> unsupportedProviderIdentityApis() {
        Set<String> result = new HashSet<String>();
        result.add("getCallingPackage()Ljava/lang/String;");
        result.add("getCallingPackageUnchecked()Ljava/lang/String;");
        result.add("getCallingAttributionTag()Ljava/lang/String;");
        result.add("getCallingAttributionSource()Landroid/content/AttributionSource;");
        result.add("clearCallingIdentity()Landroid/content/ContentProvider$CallingIdentity;");
        result.add("restoreCallingIdentity(Landroid/content/ContentProvider$CallingIdentity;)V");
        return Collections.unmodifiableSet(result);
    }

    private static void add(
            Map<String, String> result, String name, String descriptor, String bridge) {
        result.put(name + descriptor, bridge);
    }
}
