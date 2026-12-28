"""Prepare an experimental front end in build/. No changes to the installed compiler."""
import os
from pathlib import Path
root = Path(__file__).resolve().parents[2]
source = root / "compiler/frontend/src/main/kotlin/org/kzig/frontend/K2Frontend.kt"
work = Path(os.environ["SDK_WORK"])
original = source.read_text(encoding="utf-8")
anchor = '                moduleName = "kzig"'
assert original.count(anchor) == 1
extra = """
                allowKotlinPackage = true
                if (System.getenv("KZIG_STDLIB_FRIEND") == "1") {
                    friendPaths = arrayOf(classpath!!)
                    stdlibCompilation = true
                    dontWarnOnErrorSuppression = true
                    companionBlocks = true
                    optIn = arrayOf("kotlin.ExperimentalMultiplatform", "kotlin.contracts.ExperimentalContracts",
                        "kotlin.ExperimentalStdlibApi", "kotlin.ExperimentalUnsignedTypes")
                }
"""
(work / "K2Frontend.kt").write_text(original.replace(anchor, anchor + extra), encoding="utf-8")
