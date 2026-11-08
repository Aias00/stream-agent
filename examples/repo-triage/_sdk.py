"""Load the installed SDK; a source checkout may use the repository's SDK tree."""
try:
    from stream_agent import CapacityGate,PressureGate,PressurePolicy
except ModuleNotFoundError as error:
    if error.name!='stream_agent':raise
    from pathlib import Path
    import sys
    source=Path(__file__).resolve().parents[2]/'sdk/python'
    if not (source/'stream_agent/__init__.py').is_file():raise
    sys.path.insert(0,str(source))
    from stream_agent import CapacityGate,PressureGate,PressurePolicy
