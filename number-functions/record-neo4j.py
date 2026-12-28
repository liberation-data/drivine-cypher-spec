#!/usr/bin/env python3
"""
Records again the answers gen.py writes its cases from, number-functions/neo4j-answers.json, as text-functions/record-neo4j.py
records that sweep's: each statement gen.py makes, run on Neo4j over the node the sweep reads, its rows or the start of its
failure (liberation-data/drivine-cypher-spec#1010).

    python3 number-functions/record-neo4j.py [--image neo4j:2026.11.0]

It needs Docker. It starts its own container, on a free port, and removes it when it is done. Then run gen.py.
"""
import importlib.util
import os

HERE = os.path.dirname(os.path.abspath(__file__))
spec = importlib.util.spec_from_file_location("record", os.path.join(HERE, "..", "text-functions", "record-neo4j.py"))
record = importlib.util.module_from_spec(spec)
spec.loader.exec_module(record)

if __name__ == "__main__":
    record.main(HERE)
