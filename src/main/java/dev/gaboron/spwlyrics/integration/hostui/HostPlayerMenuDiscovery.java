package dev.gaboron.spwlyrics.integration.hostui;

import dev.gaboron.spwlyrics.spwhooks.DesktopHooks;
import dev.gaboron.spwlyrics.spwhooks.SpwHooks;
import static dev.gaboron.spwlyrics.integration.hostui.HostBytecodeIndex.*;

/** Finds the player menu builder so the host keeps ownership of rendering and existing actions. */
public final class HostPlayerMenuDiscovery {
    public record Targets(Method builder, int scopeParameter) {}

    public static Targets discover(ClassLoader loader) throws ReflectiveOperationException {
        var method = new SpwHooks(loader).resolve(DesktopHooks.PLAYER_MENU);
        var descriptor = java.lang.invoke.MethodType.methodType(method.getReturnType(), method.getParameterTypes());
        var key = new Method(method.getDeclaringClass().getName().replace('.', '/'), method.getName(),
                descriptor.toMethodDescriptorString());
        return new Targets(key, method.getParameterCount() - 1);
    }
}
