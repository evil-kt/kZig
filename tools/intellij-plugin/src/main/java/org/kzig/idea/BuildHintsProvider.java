package org.kzig.idea;

import com.intellij.codeInsight.hints.declarative.*;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiFile;
import kotlin.Unit;
import java.nio.file.Path;
import java.util.List;
import java.util.HashMap;

public final class BuildHintsProvider implements InlayHintsProvider {
    @Override
    public InlayHintsCollector createCollector(PsiFile file, Editor editor) {
        VirtualFile source = file.getVirtualFile();
        String base = file.getProject().getBasePath();
        if (base == null || source == null || !source.isInLocalFileSystem() || !"kt".equals(source.getExtension())) return null;
        Path project = Path.of(base);
        Path path = source.toNioPath();
        return (OwnBypassCollector) (psi, sink) -> {
            Document document = editor.getDocument();
            List<IndexReader.Hint> hints = IndexReader.find(project, path, document.getImmutableCharSequence(), () -> {
                FileDocumentManager manager = FileDocumentManager.getInstance();
                var dirty = new HashMap<Path, CharSequence>();
                for (Document other : manager.getUnsavedDocuments()) {
                    if (other == document) continue;
                    VirtualFile input = manager.getFile(other);
                    if (input == null || !input.isInLocalFileSystem() || !"kt".equals(input.getExtension())) continue;
                    Path target = input.toNioPath();
                    if (target.startsWith(project)) dirty.put(target, other.getImmutableCharSequence());
                }
                return dirty;
            });
            for (var item : hints) {
                if (item.line() < 0 || item.line() >= document.getLineCount() || item.column() < 0) continue;
                int start = document.getLineStartOffset(item.line());
                if (item.column() > document.getLineEndOffset(item.line()) - start) continue;
                render(item, start, sink);
            }
        };
    }

    static void render(IndexReader.Hint item, int start, InlayTreeSink sink) {
        InlayPosition position = item.before()
            ? new InlineInlayPosition(start + item.column(), false, 0)
            : new EndOfLinePosition(item.line());
        String tooltip = item.detail().replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        sink.addPresentation(position, List.of(), tooltip, HintFormat.Companion.getDefault(), builder -> {
            builder.text(item.label(), null);
            return Unit.INSTANCE;
        });
    }
}
