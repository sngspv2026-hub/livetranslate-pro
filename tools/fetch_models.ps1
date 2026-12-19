$ErrorActionPreference = "Stop"
$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$Python = if (Test-Path "C:\Projekt\Camera\.venv\Scripts\python.exe") { "C:\Projekt\Camera\.venv\Scripts\python.exe" } else { "python" }
& $Python -m pip install --quiet --upgrade pip
& $Python -m pip install --quiet torch --index-url https://download.pytorch.org/whl/cpu
& $Python -m pip install --quiet transformers sentencepiece onnx onnxruntime
& $Python "$ScriptDir\fetch_models.py"
