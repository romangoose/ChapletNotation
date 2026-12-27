import json
from typing import Protocol
from .ast import Symbol, Range, Sequence, Track
from .semantics import CounterState
from .engine import NotationEngine, EvalResult, TrackEval


class Renderer(Protocol):
    def render(self, engine: NotationEngine, result: EvalResult) -> str: ...


def _is_flat_range(n) -> bool:
    return isinstance(n, Range) and isinstance(n.body, Symbol) and not n.name


# ---------- TextRenderer (прежний format_counter) ----------

def format_counter(state: CounterState) -> str:
    node = state.node
    if isinstance(node, Track):
        return " > ".join(format_counter(c) for c in state.children)
    if isinstance(node, Symbol):
        return ""
    if isinstance(node, Sequence):
        if all(_is_flat_range(m) for m in node.members):
            total = sum((m.count if m.count is not None else 1) for m in node.members)
            cur = 0
            for child in state.children:
                if child.status == 'completed':
                    cur += child.max_val
                elif child.status == 'active':
                    if child.counter is not None:
                        cur += child.counter
                    break
            return f"({cur}/{total})"
        parts = [format_counter(c) for c in state.children]
        joined = " + ".join(parts)
        if any(isinstance(c.node, Sequence) for c in state.children):
            return "(" + joined + ")"
        return joined
    if isinstance(node, Range):
        c, m = state.counter, state.max_val
        if state.status == 'not_started' and m is not None:
            c = 0
        if node.name and m == 1:
            s = f"{node.name}(0)" if state.status == 'active' else node.name
        elif m is None:
            s = f"{node.name}({c})" if node.name else f"({c})"
        else:
            s = f"{node.name}({c}/{m})" if node.name else f"({c}/{m})"
        if state.children:
            inner = format_counter(state.children[0])
            if inner:
                s = s + ":" + inner
        return s
    return ""


class TextRenderer:
    def render(self, engine, result) -> str:
        return "\n".join(format_counter(t.state) for t in result.tracks)


# ---------- AnsiTextRenderer ----------

class AnsiTextRenderer:
    """То же, что TextRenderer, но с цветом по статусу узла."""

    COLORS = {
        'active':      '\x1b[1;32m',
        'completed':   '\x1b[2m',
        'not_started': '\x1b[2;37m',
        'infinite':    '\x1b[36m',
    }
    RESET = '\x1b[0m'

    def _c(self, text: str, status: str) -> str:
        return f"{self.COLORS.get(status, '')}{text}{self.RESET}"

    def render(self, engine, result) -> str:
        return "\n".join(self._state(t.state) for t in result.tracks)

    def _state(self, state: CounterState) -> str:
        node = state.node
        if isinstance(node, Track):
            return " > ".join(self._state(c) for c in state.children)
        if isinstance(node, Symbol):
            return self._c(node.name, state.status)
        if isinstance(node, Range):
            c, m = state.counter, state.max_val
            if state.status == 'not_started' and m is not None:
                c = 0
            if node.name and m == 1:
                label = f"{node.name}(0)" if state.status == 'active' else node.name
            elif m is None:
                label = f"{node.name}({c})" if node.name else f"({c})"
            else:
                label = f"{node.name}({c}/{m})" if node.name else f"({c}/{m})"
            colored = self._c(label, state.status)
            if state.children:
                inner = self._state(state.children[0])
                if inner:
                    colored += ":" + inner
            return colored
        if isinstance(node, Sequence):
            if all(_is_flat_range(m) for m in node.members):
                total = sum((m.count if m.count is not None else 1)
                            for m in node.members)
                cur = 0
                for child in state.children:
                    if child.status == 'completed':
                        cur += child.max_val
                    elif child.status == 'active':
                        if child.counter is not None:
                            cur += child.counter
                        break
                return self._c(f"({cur}/{total})", state.status)
            return " + ".join(self._state(c) for c in state.children)
        return ""


# ---------- JsonRenderer ----------

class JsonRenderer:
    def render(self, engine, result) -> str:
        return json.dumps(self._serialize(engine, result),
                          ensure_ascii=False, indent=2)

    def _serialize(self, engine, result: EvalResult) -> dict:
        return {
            'ticks': result.ticks,
            'active_beads': result.active_beads,
            'beads': sorted(engine.get_all_bead_names()),
            'tracks': [self._track(t) for t in result.tracks],
        }

    def _track(self, t: TrackEval) -> dict:
        return {'active_bead': t.active_bead, 'state': self._state(t.state)}

    def _state(self, s: CounterState) -> dict:
        return {
            'node_type': type(s.node).__name__,
            'name': getattr(s.node, 'name', None),
            'counter': s.counter,
            'max_val': s.max_val,
            'completing': s.completing,
            'status': s.status,
            'children': [self._state(c) for c in s.children],
        }