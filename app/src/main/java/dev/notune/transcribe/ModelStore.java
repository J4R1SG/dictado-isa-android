package dev.notune.transcribe;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Which speech models the app can use: the bundled Parakeet model (absent in
 * F-Droid builds) and GGUF files imported into {@code files/models/}. The
 * selection is the {@code active_model} marker file read by the Rust engine
 * loader: the file name of an imported model, absent/empty = bundled model.
 */
public final class ModelStore {
    private static final String TAG = "ModelStore";
    private static final String ACTIVE_MODEL_FILE = "active_model";
    /** Asset directory of the bundled model (see src/assets.rs). */
    private static final String BUILTIN_ASSET_DIR = "builtin-model";

    /** Engine status when there is nothing to load (NO_MODEL_STATUS in src/engine.rs). */
    public static final String NO_MODEL_STATUS = "Error: no speech model installed";

    /** The bundled model, offered as the first download when it isn't bundled. */
    public static final String RECOMMENDED_NAME = "Parakeet Ultra";
    public static final String RECOMMENDED_SIZE = "486 MB";
    public static final String RECOMMENDED_URL =
            "https://huggingface.co/handy-computer/parakeet-ultra-gguf/resolve/main/parakeet-ultra-Q4_K_M.gguf";
    /** File name, exact size and SHA-256 of the recommended model (same as modelPackFiles in app/build.gradle.kts). */
    public static final String RECOMMENDED_FILE = "parakeet-ultra-Q4_K_M.gguf";
    public static final long RECOMMENDED_BYTES = 486280096L;
    public static final String RECOMMENDED_SHA256 =
            "c69b7a5f9071a7afd8a1818ef7ae542c386c4b01ed0cac380c19a99947646bf9";

    private static Boolean builtin;

    private ModelStore() {}

    /** True if this build bundles a model (F-Droid builds don't). */
    public static synchronized boolean hasBuiltinModel(Context ctx) {
        if (builtin == null) {
            boolean found = false;
            try {
                String[] names = ctx.getAssets().list(BUILTIN_ASSET_DIR);
                if (names != null) {
                    for (String name : names) {
                        if (isGguf(name)) found = true;
                    }
                }
            } catch (IOException e) {
                Log.w(TAG, "Failed to list bundled model assets", e);
            }
            builtin = found;
        }
        return builtin;
    }

    public static boolean hasAnyModel(Context ctx) {
        return hasBuiltinModel(ctx) || !importedModels(ctx).isEmpty();
    }

    public static File modelsDir(Context ctx) {
        File dir = new File(ctx.getFilesDir(), "models");
        dir.mkdirs();
        return dir;
    }

    /** File names of the imported models, sorted for display. */
    public static List<String> importedModels(Context ctx) {
        List<String> names = new ArrayList<>();
        File[] files = modelsDir(ctx).listFiles((dir, name) -> isGguf(name));
        if (files != null) {
            for (File f : files) names.add(f.getName());
        }
        names.sort(String.CASE_INSENSITIVE_ORDER);
        return names;
    }

    /**
     * A safe file name for an imported model, from what the file provider calls it: only the last
     * path part is kept ("primary:Download/x.gguf" gives "x.gguf"), and names that could point
     * outside the models folder or are hidden are refused (null).
     */
    static String safeModelName(String name) {
        if (name == null) return null;
        String n = name.replace((char) 92, '/');
        n = n.substring(n.lastIndexOf('/') + 1).trim();
        if (n.isEmpty() || n.startsWith(".") || n.contains("..") || n.indexOf((char) 0) >= 0 || n.length() > 150) return null;
        return isGguf(n) ? n : null;
    }

    static boolean isGguf(String name) {
        return name.toLowerCase(Locale.ROOT).endsWith(".gguf");
    }

    /** The selected imported model, or "" for the bundled one. */
    public static String activeModel(Context ctx) {
        File f = new File(ctx.getFilesDir(), ACTIVE_MODEL_FILE);
        if (!f.exists()) return "";
        try {
            return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            return "";
        }
    }

    /** Selects an imported model; null or "" selects the bundled one. */
    public static void setActiveModel(Context ctx, String fileName) {
        File f = new File(ctx.getFilesDir(), ACTIVE_MODEL_FILE);
        if (fileName == null || fileName.isEmpty()) {
            f.delete();
            return;
        }
        try {
            Files.write(f.toPath(), fileName.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.e(TAG, "Failed to write " + ACTIVE_MODEL_FILE, e);
        }
    }

    /**
     * Keeps the selection pointing at a model that exists: a deleted model
     * falls back to the bundled one, or without one to the first imported
     * model. Returns the (possibly updated) selection.
     */
    public static String ensureValidSelection(Context ctx) {
        String active = activeModel(ctx);
        List<String> names = importedModels(ctx);
        if (!active.isEmpty() && names.contains(active)) return active;
        if (active.isEmpty() && hasBuiltinModel(ctx)) return active;

        String fallback = hasBuiltinModel(ctx) || names.isEmpty() ? "" : names.get(0);
        if (!fallback.equals(active)) setActiveModel(ctx, fallback);
        return fallback;
    }

    /** An engine status for display, with the no-model error translated. */
    public static String displayStatus(Context ctx, String status) {
        return NO_MODEL_STATUS.equals(status) ? ctx.getString(R.string.no_model_short) : status;
    }
}
