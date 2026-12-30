# Any copyright is dedicated to the Public Domain.
# https://creativecommons.org/publicdomain/zero/1.0/

import re
from typing import List, Optional
from .ast import Node, Symbol, Range, Sequence


_TOKEN_RE = re.compile(r'''
    (?P<NUMBER>\d+)
  | (?P<ID>[^\W\d][^\W]*)
  | (?P<STRING>"(?:[^"]|"")*")
  | (?P<OP>[*:/+()])
  | (?P<WS>\s+)
''', re.VERBOSE | re.UNICODE)


def split_top_level(text: str, sep: str) -> List[str]:
    parts, buf = [], []
    in_quotes = False
    i, n = 0, len(text)
    while i < n:
        ch = text[i]
        if in_quotes:
            if ch == '"':
                if i + 1 < n and text[i + 1] == '"':
                    buf.append('""'); i += 2; continue
                buf.append(ch); in_quotes = False; i += 1; continue
            buf.append(ch); i += 1
        else:
            if ch == '"':
                in_quotes = True; buf.append(ch); i += 1
            elif ch == sep:
                parts.append("".join(buf)); buf = []; i += 1
            else:
                buf.append(ch); i += 1
    if in_quotes:
        raise SyntaxError("Unterminated string literal")
    parts.append("".join(buf))
    return parts


def tokenize(text: str):
    tokens, pos, n = [], 0, len(text)
    while pos < n:
        m = _TOKEN_RE.match(text, pos)
        if not m:
            raise SyntaxError(f"Unexpected character at pos {pos}: {text[pos]!r}")
        pos = m.end()
        if m.lastgroup == 'WS':
            continue
        tokens.append((m.lastgroup, m.group()))
    return tokens


def _unquote(raw: str) -> str:
    return raw[1:-1].replace('""', '"') if raw.startswith('"') else raw


def normalize_for_sequence(node: Node) -> Node:
    if isinstance(node, Symbol):
        return Range(None, 1, node)
    if isinstance(node, Range):
        count = node.count if node.count is not None else 1
        return Range(node.name, count, _normalize_body(node.body), node.replacements)
    if isinstance(node, Sequence):
        return Sequence([normalize_for_sequence(m) for m in node.members],
                        node.replacements)
    return node


def _normalize_body(body: Node) -> Node:
    if isinstance(body, Range):
        if body.count is None:
            return Range(body.name, 1, _normalize_body(body.body), body.replacements)
        return body
    if isinstance(body, Sequence):
        return Sequence([normalize_for_sequence(m) for m in body.members],
                        body.replacements)
    return body


class Parser:
    def __init__(self, text: str):
        self.tokens = tokenize(text)
        self.pos = 0

    def peek(self, offset: int = 0):
        idx = self.pos + offset
        return self.tokens[idx] if idx < len(self.tokens) else None

    def advance(self):
        if self.pos >= len(self.tokens):
            raise SyntaxError("Unexpected end of input")
        t = self.tokens[self.pos]; self.pos += 1
        return t

    def expect(self, kind, value=None):
        t = self.advance()
        if t[0] != kind or (value is not None and t[1] != value):
            raise SyntaxError(f"Expected {kind} {value!r}, got {t}")
        return t

    def parse(self):
        node = self.parse_sequence()
        if self.pos < len(self.tokens):
            raise SyntaxError(f"Unexpected element {self.tokens[self.pos][1]!r}")
        return node

    def parse_sequence(self):
        items = [self.parse_range()]
        while self.peek() == ('OP', '+'):
            self.advance()
            items.append(self.parse_range())
        if len(items) == 1:
            return items[0]
        return Sequence([normalize_for_sequence(it) for it in items])

    def parse_range(self):
        if self.peek() is None:
            raise SyntaxError("Unexpected end of input")
        count = None
        if self.peek()[0] == 'NUMBER':
            num = int(self.advance()[1])
            if self.peek() == ('OP', '*'):
                self.advance()
            count = num
        name = None
        if (self.peek() and self.peek()[0] in ('ID', 'STRING')
                and self.peek(1) == ('OP', ':')):
            raw = self.advance()[1]; self.advance()
            name = _unquote(raw)
        elif self.peek() == ('OP', ':'):
            self.advance(); name = ''
        body = self.parse_primary()
        node = body if (count is None and name is None) else Range(name, count, body)
        if isinstance(node, Range):
            node = Range(node.name, node.count,
                         _normalize_body(node.body), node.replacements)
        while self.peek() == ('OP', '/'):
            self.advance()
            sym = self.parse_symbol_ref()
            node = _attach_replacement(node, sym)
        return node

    def parse_primary(self):
        tok = self.peek()
        if tok is None:
            raise SyntaxError("Unexpected end of input")
        if tok == ('OP', '('):
            self.advance()
            node = self.parse_sequence()
            self.expect('OP', ')')
            return node
        if tok[0] in ('ID', 'STRING') and self.peek(1) == ('OP', ':'):
            return self.parse_range()
        if tok[0] in ('ID', 'STRING'):
            t = self.advance()
            return Symbol(_unquote(t[1]) if t[0] == 'STRING' else t[1])
        if tok[0] == 'NUMBER':
            return self.parse_range()
        raise SyntaxError(f"Expected expression got {tok[1]!r}")

    def parse_symbol_ref(self):
        t = self.advance()
        if t[0] == 'ID':
            return t[1]
        if t[0] == 'STRING':
            return _unquote(t[1])
        raise SyntaxError(f"Expected symbol reference, got {t}")


def _attach_replacement(node: Node, sym: str) -> Node:
    if isinstance(node, Range):
        return Range(node.name, node.count, node.body, node.replacements + [sym])
    if isinstance(node, Sequence):
        return Sequence(node.members, node.replacements + [sym])
    if isinstance(node, Symbol):
        return Range(None, None, node, [sym])
    raise SyntaxError(f"Cannot attach replacement to {node!r}")
