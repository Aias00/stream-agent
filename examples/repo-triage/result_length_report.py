"""Read-only answer length statistics; outputs counts/quantiles, never answer content."""
import argparse
import json
import math
import sqlite3
from pathlib import Path


def report(path):
    with sqlite3.connect('file:'+str(Path(path).expanduser().absolute())+'?mode=ro',uri=True) as db:
        if not db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='result_lengths'").fetchone():
            return {'tasks':0,'fields':{}}
        rows=[json.loads(r[0]) for r in db.execute('SELECT lengths FROM result_lengths')]
    fields={}
    for key in sorted({k for row in rows for k in row}):
        values=sorted(row[key] for row in rows if key in row)
        fields[key]={'samples':len(values),'min':values[0],'max':values[-1],
                     **{'p'+str(p):values[max(0,math.ceil(len(values)*p/100)-1)] for p in (50,95,99)}}
    return {'tasks':len(rows),'unit':'Unicode code points, except json_utf8_bytes','fields':fields}

if __name__=='__main__':
    parser=argparse.ArgumentParser(description=__doc__);parser.add_argument('--db',required=True)
    print(json.dumps(report(parser.parse_args().db),ensure_ascii=False,sort_keys=True))
