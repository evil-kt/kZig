"""Experimental classpath overlay for stdlib audit only. Never edits the product."""
from pathlib import Path
import os,subprocess
src=Path(__file__).resolve().parents[2]/'compiler/lowering/src/main/kotlin'
out=Path(os.environ["SDK_WORK"])
cp=os.environ["SDK_CP"]
body=src/"org/kzig/lowering/Body.kt"
anchor="val qualified = target.fqNameWhenAvailable?.asString()"
text=body.read_text()
assert text.count(anchor)==1
(out/"Body.kt").write_text(text.replace(anchor,anchor+""".takeUnless { name ->
            target.parent is IrFile && name?.startsWith("kotlin.") == true
        }"""))
jars=os.pathsep.join(j for j in cp.split(os.pathsep) if not Path(j).name.startswith("lowering-"))
subprocess.run([str(Path(os.environ["JAVA_HOME"])/"bin/java"),"-Xmx1100m","-cp",cp,
    "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler","-no-stdlib","-no-reflect","-cp",jars,
    "-module-name","org.kzig_lowering","-d",out/"prefer-source",
    out/"Body.kt",*(x for x in sorted(src.rglob("*.kt")) if x!=body)],check=True)
