package org.kzig.idea;

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ProjectManager;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.openapi.vfs.newvfs.BulkFileListener;
import com.intellij.openapi.vfs.newvfs.events.VFileEvent;
import com.intellij.openapi.vfs.newvfs.events.VFileMoveEvent;
import com.intellij.openapi.vfs.newvfs.events.VFilePropertyChangeEvent;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiManager;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Invalidate matching snapshots as part of the VFS event, then schedule
 * reanalysis outside the VFS write action and only for open Kotlin editors. */
public final class BuildIndexListener implements BulkFileListener {
    static Path origin(String path) {
        if (!path.endsWith(".kzig.json")) return null;
        try {
            Path index = Path.of(path);
            Path parent = index.getParent();
            if (parent == null || !parent.endsWith("build/generated/kzig")) return null;
            Path module = parent.getParent().getParent().getParent();
            if (module != null) IndexReader.invalidate(index);
            return module;
        } catch (InvalidPathException ignored) {
            return null;
        }
    }

    @Override
    public void after(List<? extends VFileEvent> events) {
        Set<Path> modules = new HashSet<>();
        for (VFileEvent event : events) {
            changed(event.getPath(), modules);
            if (event instanceof VFileMoveEvent move) changed(move.getOldPath(), modules);
            if (event instanceof VFilePropertyChangeEvent property && property.isRename()) {
                changed(property.getOldPath(), modules);
            }
        }
        if (modules.isEmpty()) return;
        ApplicationManager.getApplication().invokeLater(() -> refresh(modules));
    }

    static void changed(String path, Set<Path> modules) {
        if (path.endsWith(".kt")) {
            try {
                modules.addAll(IndexReader.sourceChanged(Path.of(path)));
            } catch (InvalidPathException ignored) {
                // Non-local virtual files are not part of a build snapshot.
            }
        } else {
            Path module = origin(path);
            if (module != null) modules.add(module);
        }
    }

    private static void refresh(Set<Path> modules) {
        ProjectManager manager = ProjectManager.getInstanceIfCreated();
        if (manager == null) return;
        for (Project project : manager.getOpenProjects()) {
            if (project.isDisposed() || !project.isInitialized()) continue;
            String root = project.getBasePath();
            if (root == null || modules.stream().noneMatch(module -> module.startsWith(root))) continue;
            for (VirtualFile source : FileEditorManager.getInstance(project).getOpenFiles()) {
                if (!source.isValid() || !source.isInLocalFileSystem() || !"kt".equals(source.getExtension())) continue;
                if (modules.stream().noneMatch(source.toNioPath()::startsWith)) continue;
                PsiFile file = PsiManager.getInstance(project).findFile(source);
                if (file != null) DaemonCodeAnalyzer.getInstance(project).restart(file, "kZig index changed");
            }
        }
    }
}
