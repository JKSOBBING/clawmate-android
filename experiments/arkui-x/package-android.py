"""Compatibility entry point for the original probe packaging command."""
from pathlib import Path
from runpy import run_path

_package = Path(__file__).resolve().parents[2] / "tools/arkui-x/package-android.py"
if __name__ == "__main__":
    run_path(str(_package), run_name="__main__")
else:
    export_runtime = run_path(str(_package))["export_runtime"]
