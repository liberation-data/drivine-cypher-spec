#!/usr/bin/env python3
"""
Writes writes.yaml's two cases "Each function of numbers' argument of each kind" (liberation-data/drivine-cypher-spec#1010):
every function of numbers, at each argument it takes, given a value of each kind, in a RETURN and in a WITH's WHERE, with
the answer Neo4j 2026.11.0 gave each, which neo4j-answers.json holds (record-neo4j.py records it again).

    python3 number-functions/gen.py

It replaces the cases between their two marker comments in writes.yaml, and changes nothing else. The values of each kind,
the node they are read from, and the way a step is written are text-functions/gen.py's (#1004). round() of two arguments
is that sweep's, so it isn't swept again here; the rounding mode of round() of three, a text the statement writes, is not
swept, nor are cot() and haversin(), which fail alike (the compiler's NumberOfKindSqliteTest tests them). A step's
answer is Neo4j's, for the SQL stores too, but where the SQL stores give another, by a rule the spec
records, which the step's note names; each such statement is then two steps, one for Neo4j and one for the SQL stores:

- Within a WHERE, a value of another kind, or round()'s precision that is an infinity, gives null on the SQL stores, where
  Neo4j fails (#1010, #1004, #453).
- exp() and sin() of three values give, on Postgres and Oracle, a double that differs from Java's in its last digit
  (LAST_DIGIT, measured).
- A function whose value of a finite number is NaN or an infinity (asin(1.5)) fails on the SQL stores, whose JSON holds
  neither, where Neo4j gives it (queries.yaml's "Functions of numbers that give NaN or an infinity").
"""
import importlib.util
import json
import os
import re

HERE = os.path.dirname(os.path.abspath(__file__))
WRITES = os.path.join(HERE, "..", "writes.yaml")
_spec = importlib.util.spec_from_file_location("text_gen", os.path.join(HERE, "..", "text-functions", "gen.py"))
text_gen = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(text_gen)

NEO4J = text_gen.NEO4J
KINDS = text_gen.KINDS
NON_FINITE = text_gen.NON_FINITE
PREFIX = text_gen.PREFIX
NODE = text_gen.NODE
# Each argument's value where another argument is the one of each kind: a number each function takes, and a precision.
DEFAULTS = {"x": "0.5", "y": "1", "p": "1", "mode": "'HALF_UP'"}
SINGLE = ["abs", "sign", "round", "ceil", "floor", "sqrt", "exp", "log", "log10", "sin", "cos", "tan", "asin", "acos", "atan", "degrees", "radians", "isNaN"]
FUNCTIONS = [(name, ["x"]) for name in SINGLE] + [("round", ["x", "p", "mode"]), ("atan2", ["x", "y"])]
ROLES = {"round/3": ["number", "precision", "mode"], "atan2/2": ["y", "x"]}
# The arguments swept: each but round()'s mode.
SWEPT = {"round/3": [0, 1]}

BEGIN = "  # number-functions/gen.py's cases, from here: generated, see number-functions/gen.py.\n"
END = "  # number-functions/gen.py's cases, to here.\n"


def role(name, arity, place):
    return ROLES.get(f"{name}/{arity}", ["number"])[int(place)]


def statements():
    """Each statement of the sweep, in order: its id, function/arity/argument/kind/form, and its Cypher."""
    for name, args in FUNCTIONS:
        for place in SWEPT.get(f"{name}/{len(args)}", range(len(args))):
            for kind, value in KINDS.items():
                given = [DEFAULTS[a] for a in args]
                given[place] = value
                call = f"{name}({', '.join(given)})"
                key = f"{name}/{len(args)}/{place}/{kind}"
                yield f"{key}/ret", PREFIX + f"RETURN {call} AS r"
                yield f"{key}/where", PREFIX + f"WHERE {call} IS NOT NULL RETURN count(*) AS r"


# What Postgres's and Oracle's libraries give where Java's Math, which Neo4j and SQLite's drivine_math work out by, differs
# in the double's last digit (measured on each).
LAST_DIGIT = {"exp/1/0/int": 2.718281828459045, "exp/1/0/c_int": 2.718281828459045, "sin/1/0/float": 0.9974949866040544}
# The stores whose library gives those, and the SQL store that works them out as Java does.
LIBRARY = ["postgres", "oracle"]

# The kinds that are finite numbers, of which a function's value may be NaN or an infinity all the same (asin(1.5)).
FINITE = ("int", "float", "c_int")


def sql_answer(key, form, answer):
    """
    What the SQL stores give for the statement [key] in [form] (ret or where), where it is not Neo4j's [answer]: the rule
    and its issue, and the rows; or None where they give Neo4j's.
    """
    planned = "fail" in answer and answer["fail"].startswith("Type mismatch")
    name, arity, place, kind = key.split("/")
    # The function's value, as the statement in a RETURN gives it, a WHERE's too.
    returned = json.load(open(os.path.join(HERE, "neo4j-answers.json")))[f"{key}/ret"]
    if kind in FINITE and "rows" in returned and any(isinstance(v, str) and v in ("NaN", "Infinity", "-Infinity") for row in returned["rows"] for v in row):
        return "NaN", None
    if form == "where" and "fail" in answer and not planned:
        return "#1010", "[0]"
    if form == "ret" and key in LAST_DIGIT:
        return "digit", f"[{LAST_DIGIT[key]!r}]"
    return None


NOTES = {
    "digit": "Postgres's and Oracle's own functions give a double that differs from Java's, which Neo4j and SQLite's drivine_math give, in its last digit (queries.yaml's \"Functions of numbers\", rounded to 10 places there).",
    "NaN": "A function of numbers whose value of a finite number is NaN or an infinity fails on the SQL stores, whose JSON holds neither, where Neo4j gives it (queries.yaml's \"Functions of numbers that give NaN or an infinity\").",
    "#1010": "Within a WHERE, null on the SQL stores, where Neo4j fails: SQL orders a predicate's conditions as it likes, so a failure there could fail a row another condition excludes (#1010, #1004, #453).",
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
        heading = None
        if (name, arity, place) != group:
            group = (name, arity, place)
            heading = f"{name}() of {arity} argument{'s' if arity != '1' else ''}: its {role(name, arity, place)} of each kind."
        differs = sql_answer(f"{name}/{arity}/{place}/{kind}", form, answer)
        neo4j_answer = dict(error=True) if "fail" in answer else dict(answer=text_gen.rows(answer, True))
        if differs is None:
            step(["neo4j"] + stores, cypher, note=heading, **neo4j_answer)
            continue
        issue, sql_rows = differs
        note = NOTES[issue] if issue not in noted else None
        noted.add(issue)
        if heading:
            note = heading + (" " + note if note else "")
        library = issue == "digit"
        step(["neo4j", "sqlite"] if library else ["neo4j"], cypher, note=note, **neo4j_answer)
        step(LIBRARY if library else stores, cypher, **(dict(error=True) if sql_rows is None else dict(answer=sql_rows)))
    return out


CASES = [
    (
        "Each function of numbers' argument of each kind, finite",
        "Every function of numbers, abs(), sign(), round() of one argument and of three, ceil(), floor(), sqrt(), exp(), log(), log10(), the trigonometric functions, atan2(), degrees(), radians() and isNaN(), at each argument it takes, given a value of each kind as the row reads it, the values text-functions/gen.py gives each text function, in a RETURN and in a WITH's WHERE (liberation-data/drivine-cypher-spec#1010). Generated by number-functions/gen.py from the answers " + NEO4J + " gave, number-functions/neo4j-answers.json, over the graph the first step writes. Where the SQL stores give another, the statement is a step for Neo4j and one for them, by a rule the first such step's note names: within a WHERE, a value of another kind is null (#1010, #1004, #453); a function whose value of a finite number is NaN fails, as JSON holds none; and three values of exp() and sin() differ in a double's last digit on Postgres and Oracle.",
        True,
    ),
    (
        "Each function of numbers' argument of each kind, NaN and the infinities stored",
        "As \"Each function of numbers' argument of each kind, finite\", of NaN, the infinity and the negative infinity stored, where a store holds them: Neo4j and Oracle all three, SQLite the infinities; Postgres's JSON holds none (liberation-data/drivine-cypher-spec#1010). Generated by number-functions/gen.py from the answers " + NEO4J + " gave, number-functions/neo4j-answers.json.",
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
        # After text-functions/gen.py's cases.
        following = text.index(text_gen.END) + len(text_gen.END)
        text = text[:following] + "\n" + block + text[following:]
    open(WRITES, "w").write(text)


if __name__ == "__main__":
    main()
