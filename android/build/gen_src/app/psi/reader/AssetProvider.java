package app.psi.reader;
import java.io.IOException;

/**
 * Provides static web frontend assets either from the filesystem (Desktop)
 * or APK assets (Android).
 */
@FunctionalInterface
public interface AssetProvider {
    byte[] loadAsset(String relPath) throws IOException;
}
