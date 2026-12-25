package dev.x2c.compiler.resource;

import static dev.x2c.compiler.resource.AssetLockVerifier.readAndVerifyAssetLock;
import static dev.x2c.compiler.resource.ColorResourceParser.parseColorStateList;
import static dev.x2c.compiler.resource.CompilationReportWriter.writeAssetCandidates;
import static dev.x2c.compiler.resource.CompilationReportWriter.writeReport;
import static dev.x2c.compiler.resource.DrawableResourceParser.parseBitmap;
import static dev.x2c.compiler.resource.DrawableResourceParser.parseDrawable;
import static dev.x2c.compiler.resource.DrawableResourceParser.validateDrawableGraph;
import static dev.x2c.compiler.resource.FileSupport.recreateDirectory;
import static dev.x2c.compiler.resource.GeneratedSourceWriter.writeGeneratedSources;
import static dev.x2c.compiler.resource.LayoutResourceParser.collectLayoutIdDeclarations;
import static dev.x2c.compiler.resource.LayoutResourceParser.parseLayout;
import static dev.x2c.compiler.resource.ResourceScanner.BITMAP_EXTENSIONS;
import static dev.x2c.compiler.resource.ResourceScanner.canonicalRoots;
import static dev.x2c.compiler.resource.ResourceScanner.discover;
import static dev.x2c.compiler.resource.SyntheticIdAllocator.assignSyntheticIds;
import static dev.x2c.compiler.resource.ValuesResourceParser.parseValues;
import static dev.x2c.compiler.resource.ValuesResourceParser.validateValueReferences;
import static dev.x2c.compiler.resource.XmlSupport.validatePackage;

import dev.x2c.compiler.ResourceCompilationException;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * Strict, deterministic pipeline for the explicitly supported Android resource subset.
 *
 * @apiNote Internal implementation; Gradle integrations use {@code ResourceCompiler}.
 */
public final class ResourceCompilationEngine {
    public void compile(
            List<File> resourceRoots,
            String generatedPackage,
            String moduleNamespace,
            File assetLockFile,
            File customViewsFile,
            int minApi,
            boolean pluginMode,
            File sourceOutput,
            File reportOutput) throws IOException {
        validatePackage(generatedPackage);
        validatePackage(moduleNamespace);
        if (minApi < 21) {
            throw new ResourceCompilationException("x2c.minApi must be at least 21");
        }
        recreateDirectory(sourceOutput.toPath());
        // The directory is shared with the packaging tasks; only this compiler's reports are stale.
        for (String report : new String[] {
                "report.json", "resource-names.json", "assets-candidates.json"}) {
            java.nio.file.Files.deleteIfExists(reportOutput.toPath().resolve(report));
        }

        Model model = new Model(
                CustomViewRegistry.load(customViewsFile),
                HostResourceDependencies.disabled(),
                minApi,
                pluginMode);
        List<File> uniqueRoots = canonicalRoots(resourceRoots, pluginMode);
        List<ResourceFile> files = pluginMode
                ? discover(uniqueRoots) : ResourceScanner.discoverHostBacked(uniqueRoots);
        if (pluginMode) parsePluginResources(files, model);
        else collectHostResourceNames(files, model);
        for (ResourceFile file : files) {
            if (file.kind.equals("layout")) {
                String name = XmlSupport.resourceNameFromFile(file.file);
                if (model.layoutFiles.put(name, file) != null && pluginMode) {
                    throw new ResourceCompilationException(
                            file.file.getAbsolutePath() + ": Duplicate layout resource: " + name);
                }
            }
        }
        for (ResourceFile file : model.layoutFiles.values()) {
            collectLayoutIdDeclarations(file, model);
        }
        for (ResourceFile file : model.layoutFiles.values()) {
            parseLayout(file, model);
        }
        assignSyntheticIds(generatedPackage, model);

        if (pluginMode) {
            writeAssetCandidates(reportOutput.toPath(), model);
        }
        Map<String, LockedAsset> lockedAssets = pluginMode
                ? readAndVerifyAssetLock(assetLockFile, model.bitmaps)
                : java.util.Collections.emptyMap();
        writeGeneratedSources(sourceOutput.toPath(), generatedPackage, moduleNamespace, model,
                lockedAssets, pluginMode);
        writeReport(reportOutput.toPath(), generatedPackage, files, model, lockedAssets, pluginMode);
    }

    private static void parsePluginResources(List<ResourceFile> files, Model model)
            throws IOException {
        for (ResourceFile file : files) {
            if (file.kind.equals("values")) {
                parseValues(file, model, true);
            }
        }
        ValuesResourceParser.resolveAliases(model);
        // Plugin styles are build-time macros only; fail closed on any invalid one.
        StyleInliner.validateAll(model);
        validateValueReferences(model);
        for (ResourceFile file : files) {
            if (file.kind.equals("color")) {
                parseColorStateList(file, model);
            }
        }
        for (ResourceFile file : files) {
            if (file.kind.equals("drawable") && file.extension.equals("xml")) {
                model.declaredDrawables.add(XmlSupport.resourceNameFromFile(file.file));
                parseDrawable(file, model);
            } else if (file.kind.equals("drawable") && BITMAP_EXTENSIONS.contains(file.extension)) {
                model.declaredDrawables.add(XmlSupport.resourceNameFromFile(file.file));
                parseBitmap(file, model);
            }
        }
        validateDrawableGraph(model);
        // Host resource dependencies are intentionally visible only while parsing layouts.
        // Plugin-owned values and generated drawables must remain fully self-contained.
        model.hostResources = HostResourceDependencies.inferred();
    }

    /** Normal mode reads values and drawables from Android Resources; layouts only need the names. */
    private static void collectHostResourceNames(List<ResourceFile> files, Model model) {
        for (ResourceFile file : files) {
            if (file.kind.equals("values")) {
                ValuesResourceParser.collectValueNames(file, model);
                continue;
            }
            if (!file.kind.equals("color") && !file.kind.equals("drawable")) continue;
            // The name of a nine-patch (panel.9.png) ends at the first dot.
            String fileName = file.file.getName();
            String name = fileName.substring(0, fileName.indexOf('.') < 0
                    ? fileName.length() : fileName.indexOf('.'));
            if (file.kind.equals("color")) {
                model.colorKinds.put(name, "selector");
                continue;
            }
            boolean bitmap = BITMAP_EXTENSIONS.contains(file.extension);
            model.declaredDrawables.add(name);
            model.drawableKinds.put(name, bitmap ? "bitmap" : "host");
            if (bitmap) model.bitmaps.put(name, new BitmapAsset());
            else collectLayoutIdDeclarations(file, model);
        }
    }
}
