package dev.gaboron.spwlyrics.integration.hostui;

import java.lang.reflect.Modifier;
import static dev.gaboron.spwlyrics.integration.hostui.HostBytecodeIndex.*;

/** Finds the player menu builder so the host keeps ownership of rendering and existing actions. */
public final class HostPlayerMenuDiscovery {
    private static final String SCOPE = "com/moriafly/salt/ui/popup/PopupMenuScope";
    private static final String SCOPE_TYPE = "L" + SCOPE + ";";
    public record Targets(Method builder, int scopeParameter) {}

    public static Targets discover(HostBytecodeIndex index) {
        var builders = index.methods().stream().filter(body ->
            Modifier.isStatic(body.flags()) && body.method().descriptor().endsWith(SCOPE_TYPE + ")Lkotlin/Unit;")
                && body.calls().stream().anyMatch(call -> call.owner().equals("com/xuncorp/voxzen/util/AppConfig")
                    && call.name().equals("getDesktopLyrics") && call.descriptor().equals("()Z"))
                && body.calls().stream().anyMatch(call -> call.owner().equals(SCOPE) && call.name().equals("item$default"))
        ).map(Body::method).toList();
        if (builders.size() != 1) {
            throw new IllegalStateException("player lyrics menu builder: expected one match, found " + builders.size());
        }
        var builder = builders.getFirst();
        return new Targets(builder, builder.type().parameterCount() - 1);
    }
}
