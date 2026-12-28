package org.kzig.idea;

import com.intellij.codeInsight.hints.declarative.*;
import kotlin.Unit;
import kotlin.jvm.functions.Function1;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PresentationTest {
    @SuppressWarnings("unchecked")
    @Test void submitsVirtualAnnotationAndEndOfLineSummaryToTheSdk() {
        var positions = new ArrayList<InlayPosition>();
        var labels = new ArrayList<String>();
        var tooltips = new ArrayList<String>();
        var loader = getClass().getClassLoader();
        var builder = (PresentationTreeBuilder) Proxy.newProxyInstance(loader, new Class<?>[]{PresentationTreeBuilder.class},
            (proxy, method, args) -> {
                assertEquals("text", method.getName());
                labels.add((String) args[0]);
                return null;
            });
        var sink = (InlayTreeSink) Proxy.newProxyInstance(loader, new Class<?>[]{InlayTreeSink.class},
            (proxy, method, args) -> {
                assertEquals("addPresentation", method.getName());
                positions.add((InlayPosition) args[0]);
                tooltips.add((String) args[2]);
                assertInstanceOf(HintFormat.class, args[3]);
                ((Function1<PresentationTreeBuilder, Unit>) args[4]).invoke(builder);
                return null;
            });
        BuildHintsProvider.render(new IndexReader.Hint(2, 4, true, "@CStruct", "B.a -> A"), 125, sink);
        BuildHintsProvider.render(new IndexReader.Hint(3, 0, false, "NONE", "slot <value>"), 180, sink);
        assertEquals(129, assertInstanceOf(InlineInlayPosition.class, positions.get(0)).getOffset());
        assertEquals(3, assertInstanceOf(EndOfLinePosition.class, positions.get(1)).getLine());
        assertEquals(List.of("@CStruct", "NONE"), labels);
        assertEquals(List.of("B.a -&gt; A", "slot &lt;value&gt;"), tooltips);
    }
}
