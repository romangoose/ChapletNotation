# Any copyright is dedicated to the Public Domain.
# https://creativecommons.org/publicdomain/zero/1.0/

from dataclasses import dataclass, field
from typing import Optional, List


class Node:
    pass


@dataclass
class Symbol(Node):
    name: str


@dataclass
class Range(Node):
    name: Optional[str]
    count: Optional[int]          # None = infinite
    body: Node
    replacements: List[str] = field(default_factory=list)


@dataclass
class Sequence(Node):
    members: List[Node]
    replacements: List[str] = field(default_factory=list)


@dataclass
class Track(Node):
    prefixes: List[Node]
    body: Range
