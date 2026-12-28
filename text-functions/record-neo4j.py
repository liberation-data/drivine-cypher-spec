#!/usr/bin/env python3
"""
Records again the answers gen.py writes its cases from, text-functions/neo4j-answers.json: each statement gen.py makes,
run on Neo4j over the node the sweep reads, its rows or the start of its failure.

    python3 text-functions/record-neo4j.py [--image neo4j:2026.11.0]

It needs Docker. It starts its own container, on a free port, and removes it when it is done. Then run gen.py.
"""
import argparse
import importlib.util
import json
import os
import socket
import subprocess
import time
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))


def generator(directory):
    """The gen.py of [directory], text-functions or number-functions (#1010), whose statements are recorded."""
    spec = importlib.util.spec_from_file_location("gen", os.path.join(directory, "gen.py"))
    gen = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(gen)
    return gen


def main(directory=HERE):
    """Records the answers of the statements [directory]'s gen.py makes, into its neo4j-answers.json."""
    gen = generator(directory)
    parser = argparse.ArgumentParser()
    parser.add_argument("--image", default="neo4j:2026.11.0")
    image = parser.parse_args().image
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        port = s.getsockname()[1]
    container = subprocess.check_output(["docker", "run", "-d", "--rm", "-p", f"{port}:7474", "-e", "NEO4J_AUTH=none", image], text=True).strip()
    try:
        url = f"http://localhost:{port}/db/neo4j/tx/commit"

        def run(cypher):
            body = json.dumps({"statements": [{"statement": cypher}]}).encode()
            request = urllib.request.Request(url, data=body, headers={"Content-Type": "application/json"})
            return json.load(urllib.request.urlopen(request, timeout=60))

        for _ in range(120):
            try:
                run("RETURN 1")
                break
            except Exception:
                time.sleep(2)
        run("MATCH (n) DETACH DELETE n")
        run("CREATE (:P {s: 'abcde', i: 1, f: 1.5, b: true, l: [1, 2], ls: ['a', 'b'], nan: 0.0/0.0, inf: 1.0/0.0, ninf: -1.0/0.0})")
        answers = {}
        for id, cypher in gen.statements():
            result = run(cypher)
            if result["errors"]:
                answers[id] = {"fail": result["errors"][0]["message"][:160]}
            else:
                answers[id] = {"rows": [r["row"] for r in result["results"][0]["data"]]}
        json.dump(answers, open(os.path.join(directory, "neo4j-answers.json"), "w"), indent=0)
        print(f"recorded {len(answers)} answers on {image}")
    finally:
        subprocess.run(["docker", "rm", "-f", container], stdout=subprocess.DEVNULL)


if __name__ == "__main__":
    main()
