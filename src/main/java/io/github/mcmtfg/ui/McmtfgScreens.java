package io.github.mcmtfg.ui;

import io.github.mcmtfg.McmtfgMod;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

public final class McmtfgScreens {
    private static final String[] ONE_ARG_NAMES = {
        "setScreen", "openScreen", "setCurrentScreen", "displayScreen", "showScreen", "setScreenAndShow"
    };
    private static final String[] TWO_ARG_NAMES = {
        "setScreen", "openScreen", "setCurrentScreen"
    };

    private static volatile boolean resolved = false;
    private static Method cachedMethod = null;
    private static Field cachedOwnerField = null;
    private static int cachedArity = 0;

    private McmtfgScreens() {}

    public static void open(Minecraft mc, Screen screen) {
        if (mc == null) return;
        try {
            if (!resolved) {
                resolve(mc);
            }
            if (cachedMethod != null) {
                Object target = (cachedOwnerField != null) ? cachedOwnerField.get(mc) : mc;
                if (target != null) {
                    if (cachedArity == 1) {
                        cachedMethod.invoke(target, screen);
                    } else if (cachedArity == 2) {
                        cachedMethod.invoke(target, screen, Boolean.FALSE);
                    }
                    return;
                }
            }
            McmtfgMod.LOGGER.error("MC-MTFG: Could not resolve Minecraft 26.4 screen opener");
        } catch (Throwable t) {
            McmtfgMod.LOGGER.error("MC-MTFG: Failed to open screen {}", screen, t);
        }
    }

    private static synchronized void resolve(Minecraft mc) {
        if (resolved) return;
        Class<?> mcClass = mc.getClass();

        for (String name : ONE_ARG_NAMES) {
            Method m = findMethod(mcClass, name, Screen.class);
            if (m != null) {
                cache(null, m, 1);
                return;
            }
        }

        for (String name : TWO_ARG_NAMES) {
            Method m = findMethod(mcClass, name, Screen.class, boolean.class);
            if (m != null) {
                cache(null, m, 2);
                return;
            }
        }

        for (Field f : mcClass.getDeclaredFields()) {
            String typeName = f.getType().getName();
            if (!typeName.contains("Screen") && !typeName.contains("Gui")) continue;
            f.setAccessible(true);
            try {
                Object owner = f.get(mc);
                if (owner == null) continue;
                Class<?> oc = owner.getClass();
                for (String name : new String[]{"setScreen", "openScreen", "set", "open", "push", "show"}) {
                    Method m = findMethod(oc, name, Screen.class);
                    if (m != null) {
                        cache(f, m, 1);
                        return;
                    }
                }
            } catch (Throwable ignored) {}
        }

        for (Method m : mcClass.getDeclaredMethods()) {
            for (Class<?> pt : m.getParameterTypes()) {
                if (pt == Screen.class) {
                    McmtfgMod.LOGGER.info("MC-MTFG: Minecraft Screen method candidate: {}", m);
                    break;
                }
            }
        }
        resolved = true;
    }

    private static Method findMethod(Class<?> cls, String name, Class<?>... params) {
        try {
            Method m = cls.getMethod(name, params);
            m.setAccessible(true);
            return m;
        } catch (NoSuchMethodException ignored) {
            try {
                Method m = cls.getDeclaredMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored2) {
                return null;
            }
        }
    }

    private static void cache(Field field, Method method, int arity) {
        cachedOwnerField = field;
        cachedMethod = method;
        cachedArity = arity;
        resolved = true;
        McmtfgMod.LOGGER.info(
            "MC-MTFG: Resolved 26.4 screen opener -> {}{}",
            field != null ? (field.getName() + ".") : "Minecraft.",
            method.getName()
        );
    }
}
