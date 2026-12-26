package io.github.lunasaw.devicesimulator.v2;

import java.util.regex.Pattern;

/** Canonical dotted decimal only. No DNS lookup or deployment authorization. */
public final class Ipv4Literal {
    private static final String OCTET = "(?:25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])";
    private static final Pattern ADDRESS = Pattern.compile("(?:" + OCTET + "\\.){3}" + OCTET);

    private Ipv4Literal() {}

    public static boolean matches(String value) {
        return value != null && ADDRESS.matcher(value).matches();
    }
}
