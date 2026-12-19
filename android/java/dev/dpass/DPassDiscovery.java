package dev.dpass;

/** Device names may be absent, shortened or cached; the service is authoritative. */
public final class DPassDiscovery {
    private DPassDiscovery() { }
    public static boolean matches(String name, boolean hasService) {
        return hasService || "DPass-S3".equals(name);
    }
}
