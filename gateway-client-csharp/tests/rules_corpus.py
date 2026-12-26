"""Writes messages of the contract, and what each breaks of its rules as the Python client says it.

    python rules_corpus.py corpus.jsonl

The test ContractTest reads the file, from the path in PLUREX_RULES_CORPUS, and holds the C# client to the same
answers: the two read the rules with different libraries. It needs the Python client installed.

Each line is a JSON list: the message's full name, the message in base64, and an issue for each rule it breaks,
as [path, message]. The messages are filled at random from values that keep and break the rules, the same ones
at each run of the same contract.
"""

import base64
import importlib
import json
import pkgutil
import random
import sys

import plurex
import protovalidate
from google.protobuf.descriptor import FieldDescriptor

TRIES = 150  # for each message of the contract

# No value ends in a line break. The C# client's library lets one pass where a pattern ends there, as .NET's
# `$` does, and the gateway then refuses the request.
DECIMALS = ["", "1", "-0.01", "1e-8", "0", "0.0", "-0", "1.", "+1", "01", "1E5", "0e5", "50000"]
NAMES = [
    "abc",
    "BTC",
    "btc",
    "1000PEPE",
    "A.B",
    "币安",
    "BTC-USD",
    "bybit",
    "plxp_abc",
    "plxp_",
    " ",
]
STRINGS = [*DECIMALS, *NAMES, "2026-01-01", "20260101", "x" * 33, "X" * 33, "X" * 32]
ENUMS = [0, 1, 1, 1, 2, 2, 3, 99]
INTEGERS = [0, 1, 2, 30, 31, 200]


def value(field):
    match field.type:
        case FieldDescriptor.TYPE_STRING:
            return random.choice(STRINGS)
        case FieldDescriptor.TYPE_ENUM:
            return random.choice(ENUMS)
        case FieldDescriptor.TYPE_BOOL:
            return random.random() < 0.5
        case FieldDescriptor.TYPE_DOUBLE | FieldDescriptor.TYPE_FLOAT:
            return random.choice([0.0, 1.5, -1.0])
        case FieldDescriptor.TYPE_BYTES:
            return b"x"
        case _:
            return random.choice(INTEGERS)


def fill(message, chance, depth=0):
    """Sets each field of a message with a chance, and one field of each oneof."""
    alone = [field for field in message.DESCRIPTOR.fields if field.containing_oneof is None]
    for field in alone + [random.choice(oneof.fields) for oneof in message.DESCRIPTOR.oneofs]:
        if random.random() > chance or (field.message_type and depth > 5):
            continue
        if field.message_type and field.message_type.GetOptions().map_entry:
            continue
        if field.is_repeated and field.message_type:
            for _ in range(random.choice([0, 1, 1, 2])):
                fill(getattr(message, field.name).add(), chance, depth + 1)
        elif field.is_repeated:
            getattr(message, field.name).extend(value(field) for _ in range(random.randrange(4)))
        elif field.message_type:
            inner = getattr(message, field.name)
            inner.SetInParent()
            if field.message_type.full_name == "google.protobuf.Timestamp":
                inner.seconds = random.choice([0, 1700000000])
            elif not field.message_type.full_name.startswith("google."):
                fill(inner, chance, depth + 1)
        else:
            setattr(message, field.name, value(field))


def issues(message):
    for violation in protovalidate.collect_violations(message):
        field = violation.proto.field  # None where the rule is of the whole message
        elements = field.elements if field else []
        yield [".".join(element.field_name for element in elements), violation.proto.message]


def main(path):
    random.seed(7)
    names = sorted(
        module.name
        for module in pkgutil.walk_packages(plurex.__path__, "plurex.")
        if module.name.endswith("_pb2") and "._buf." not in module.name
    )
    written = 0
    with open(path, "w", encoding="utf-8") as corpus:
        for module in map(importlib.import_module, names):
            for name in module.DESCRIPTOR.message_types_by_name:
                kind = getattr(module, name)
                seen = set()
                for _ in range(TRIES):
                    message = kind()
                    fill(message, random.choice([0.15, 0.5, 0.85, 0.97]))
                    data = message.SerializeToString(deterministic=True)
                    if data in seen:
                        continue
                    seen.add(data)
                    line = [message.DESCRIPTOR.full_name, base64.b64encode(data).decode()]
                    corpus.write(json.dumps([*line, sorted(issues(message))]) + "\n")
                    written += 1
    print(written, "messages")


if __name__ == "__main__":
    main(sys.argv[1])
