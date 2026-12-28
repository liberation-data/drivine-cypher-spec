#!/usr/bin/env python3
"""
Writes writes.yaml's two cases "Each text function's argument of each kind" (liberation-data/drivine-cypher-spec#1004):
every text function, at each argument it takes, given a value of each kind, in a RETURN and in a WITH's WHERE, with the
answer Neo4j 2026.11.0 gave each, which neo4j-answers.json holds (record-neo4j.py records it again).

    python3 text-functions/gen.py

It replaces the cases between their two marker comments in writes.yaml, and changes nothing else. A step's answer is
Neo4j's, for the SQL stores too, but where the SQL stores give another, by a rule the spec records, which the step's note
names; each such statement is then two steps, one for Neo4j and one for the SQL stores:

- Within a WHERE, a text function's text of another kind, round()'s precision of another kind, and a count or a precision
  that is an infinity give null on the SQL stores, where Neo4j fails (#1004, #453). A count of another kind fails, as on
  Neo4j (#997).
- round() of a number of another kind is null on the SQL stores in a statement that only reads, where Neo4j fails (#607).
- split() by a list read from a row is null on the SQL stores, where Neo4j splits by each of its texts (#1007).

The finite values are one case, run on every store. NaN, the infinity and the negative infinity stored are another, run
where a store holds them: Neo4j and Oracle all three, and SQLite the infinities. Postgres's JSON holds none of them.
"""
import json
import math
import os
import re

HERE = os.path.dirname(os.path.abspath(__file__))
WRITES = os.path.join(HERE, "..", "writes.yaml")
NEO4J = "Neo4j 2026.11.0"

# Each kind of value, as the statement reads it. c_ is one Neo4j types as any value, an item of a list of a node and it.
KINDS = {
    "text": "n.s", "int": "n.i", "float": "n.f", "bool": "n.b", "list": "n.l", "textlist": "n.ls",
    "nan": "n.nan", "inf": "n.inf", "ninf": "n.ninf", "null": "n.missing", "map": "m",
    "c_int": "[n, 1][1]", "c_text": "[n, 'x'][1]", "c_bool": "[n, true][1]", "c_nan": "[n, 0.0/0.0][1]", "c_list": "[n, [1]][1]",
}
NON_FINITE = {"nan": ["oracle"], "inf": ["oracle", "sqlite"], "ninf": ["oracle", "sqlite"]}
# Each argument's value where another argument is the one of each kind.
DEFAULTS = {"s": "'abcde'", "k": "2", "sep": "','", "x": "2.567"}
FUNCTIONS = [
    ("trim", ["s"]), ("ltrim", ["s"]), ("rtrim", ["s"]), ("toUpper", ["s"]), ("toLower", ["s"]), ("reverse", ["s"]), ("size", ["s"]),
    ("substring", ["s", "k"]), ("substring", ["s", "k", "k"]), ("left", ["s", "k"]), ("right", ["s", "k"]), ("replace", ["s", "s", "s"]),
    ("split", ["s", "sep"]), ("round", ["x", "k"]),
]
ROLES = {
    "trim/1": ["text"], "ltrim/1": ["text"], "rtrim/1": ["text"], "toUpper/1": ["text"], "toLower/1": ["text"],
    "reverse/1": ["text or list"], "size/1": ["text or list"], "substring/2": ["text", "start"], "substring/3": ["text", "start", "length"],
    "left/2": ["text", "length"], "right/2": ["text", "length"], "replace/3": ["text", "search", "replacement"],
    "split/2": ["text", "separator"], "round/2": ["number", "precision"],
}
PREFIX = "MATCH (n:P) WITH n, {k: 1} AS m "
NODE = "CREATE (:CyWrite:P {s: 'abcde', i: 1, f: 1.5, b: true, l: [1, 2], ls: ['a', 'b']})"

BEGIN = "  # text-functions/gen.py's cases, from here: generated, see text-functions/gen.py.\n"
END = "  # text-functions/gen.py's cases, to here.\n"


def statements():
    """Each statement of the sweep, in order: its id, function/arity/argument/kind/form, and its Cypher."""
    for name, args in FUNCTIONS:
        for place in range(len(args)):
            for kind, value in KINDS.items():
                given = [DEFAULTS[a] for a in args]
                given[place] = value
                call = f"{name}({', '.join(given)})"
                key = f"{name}/{len(args)}/{place}/{kind}"
                yield f"{key}/ret", PREFIX + f"RETURN {call} AS r"
                yield f"{key}/where", PREFIX + f"WHERE {call} IS NOT NULL RETURN count(*) AS r"


def scalar(value, floats):
    """[value] as YAML, JSON's own text but for a float, which keeps its point, and Neo4j's NaN and infinities ([floats])."""
    if value is None:
        return "null"
    if isinstance(value, bool):
        return "true" if value else "false"
    if isinstance(value, float):
        if math.isnan(value) or math.isinf(value):
            raise ValueError(value)
        return repr(value)
    if isinstance(value, int):
        return str(value)
    if isinstance(value, list):
        return "[" + ", ".join(scalar(v, floats) for v in value) + "]"
    if floats and value in ("NaN", "Infinity", "-Infinity"):
        return '{$float: "' + value + '"}'
    return json.dumps(value)


def rows(answer, floats):
    """Neo4j's rows of one column, as a step's rows."""
    return "[" + ", ".join(scalar(row[0], floats) for row in answer["rows"]) + "]"


def sql_answer(key, form, answer):
    """
    What the SQL stores give for the statement [key] in [form] (ret or where), where it is not Neo4j's [answer]: the rule
    and its issue, and the rows; or None where they give Neo4j's.
    """
    name, arity, place, kind = key.split("/")
    role = ROLES[f"{name}/{arity}"][int(place)]
    planned = "fail" in answer and answer["fail"].startswith("Type mismatch")
    if role == "number" and "fail" in answer and not planned:
        return "#607", "[null]" if form == "ret" else "[0]"
    if role == "separator" and kind in ("list", "textlist", "c_list"):
        return "#1007", "[null]" if form == "ret" else "[0]"
    if form == "where" and "fail" in answer and not planned:
        if role in ("start", "length") and kind not in ("inf", "ninf"):
            return None
        return "#1004", "[0]"
    return None


NOTES = {
    "#1004": "Within a WHERE, null on the SQL stores, where Neo4j fails: SQL orders a predicate's conditions as it likes, so a failure there could fail a row another condition excludes (#1004, #453).",
    "#607": "round() of a number of another kind is null on the SQL stores in a statement that only reads, where Neo4j fails (#607).",
    "#1007": "split() by a list read from a row is null on the SQL stores, where Neo4j splits by each of its texts or fails an item that is no text (#1007).",
}


def steps(finite):
    neo4j = json.load(open(os.path.join(HERE, "neo4j-answers.json")))
    out = []

    def step(only, cypher, answer=None, error=False, note=None, parameters=None):
        if note:
            out.append(f"      - note: {json.dumps(note)}")
            out.append(f"        only: [{', '.join(only)}]")
        else:
            out.append(f"      - only: [{', '.join(only)}]")
        out.append(f"        cypher: {json.dumps(cypher)}")
        if parameters:
            out.append(f"        parameters: {parameters}")
        if error:
            out.append("        error: true")
        elif answer is not None:
            out.append(f"        rows: {answer}")

    if finite:
        step(["neo4j", "sql"], NODE)
    else:
        step(["neo4j", "oracle", "sqlite"], NODE)
        step(["neo4j", "oracle"], "MATCH (n:P) SET n.nan = $nan, n.inf = $inf, n.ninf = $ninf",
             parameters='{nan: {$float: "NaN"}, inf: {$float: "Infinity"}, ninf: {$float: "-Infinity"}}')
        step(["sqlite"], "MATCH (n:P) SET n.inf = $inf, n.ninf = $ninf", parameters='{inf: {$float: "Infinity"}, ninf: {$float: "-Infinity"}}')
    group = None
    noted = set()
    for id, cypher in statements():
        name, arity, place, kind, form = id.split("/")
        if (kind in NON_FINITE) == finite:
            continue
        stores = ["sql"] if finite else NON_FINITE[kind]
        answer = neo4j[id]
        floats = name == "round"
        heading = None
        if (name, arity, place) != group:
            group = (name, arity, place)
            heading = f"{name}() of {arity} argument{'s' if arity != '1' else ''}: its {ROLES[f'{name}/{arity}'][int(place)]} of each kind."
        differs = sql_answer(f"{name}/{arity}/{place}/{kind}", form, answer)
        neo4j_answer = dict(error=True) if "fail" in answer else dict(answer=rows(answer, floats))
        if differs is None:
            step(["neo4j"] + stores, cypher, note=heading, **neo4j_answer)
            continue
        issue, sql_rows = differs
        note = NOTES[issue] if issue not in noted else None
        noted.add(issue)
        if heading:
            note = heading + (" " + note if note else "")
        step(["neo4j"], cypher, note=note, **neo4j_answer)
        step(stores, cypher, answer=sql_rows)
    return out


CASES = [
    (
        "Each text function's argument of each kind, finite",
        "Every text function, at each argument it takes, given a value of each kind as the row reads it: a text, an integer, a float, a truth value, a list of integers and one of texts, a missing value, a map a WITH binds, and an integer, a text, a truth value, NaN and a list Neo4j types as any value (an item of [n, x]), in a RETURN and in a WITH's WHERE (liberation-data/drivine-cypher-spec#1004). Generated by text-functions/gen.py from the answers " + NEO4J + " gave, text-functions/neo4j-answers.json, over the graph the first step writes. Where the SQL stores give another, the statement is a step for Neo4j and one for them, by a rule the first such step's note names: within a WHERE, a value of another kind or an infinity is null (#1004, #453); round() of a number of another kind is null in a read (#607); split() by a list read from a row is null (#1007).",
        True,
    ),
    (
        "Each text function's argument of each kind, NaN and the infinities stored",
        "As \"Each text function's argument of each kind, finite\", of NaN, the infinity and the negative infinity stored, where a store holds them: Neo4j and Oracle all three, SQLite the infinities; Postgres's JSON holds none (liberation-data/drivine-cypher-spec#1004). Generated by text-functions/gen.py from the answers " + NEO4J + " gave, text-functions/neo4j-answers.json.",
        False,
    ),
]


def main():
    text = open(WRITES).read()
    lines = []
    for name, description, finite in CASES:
        lines += ["", f"  - name: {json.dumps(name)}", f"    description: {json.dumps(description)}", "    steps:"] + steps(finite)
    block = BEGIN + "\n".join(lines).lstrip("\n").join(["", "\n"]) + END
    if BEGIN in text:
        text = re.sub(re.escape(BEGIN) + ".*?" + re.escape(END), lambda _: block, text, flags=re.S)
    else:
        # After #1004's own case, which ends where the next case begins.
        anchor = text.index("  - name: \"A text function's text, separator or replacement of a value of another kind, and a count that is NaN or an infinity\"")
        following = text.find("\n  - name: ", anchor + 1) + 1 or len(text)
        text = text[:following].rstrip("\n") + "\n\n" + block + ("\n" + text[following:] if following < len(text) else "")
    open(WRITES, "w").write(text)


if __name__ == "__main__":
    main()
