# Any copyright is dedicated to the Public Domain.
# https://creativecommons.org/publicdomain/zero/1.0/

import json
from typing import Protocol, List, Tuple, Optional, NamedTuple
from .ast import Symbol, Range, Sequence, Track
from .semantics import CounterState, find_active_leaf
from .engine import NotationEngine, EvalResult, TrackEval


class Renderer(Protocol):
    def render(self, engine: NotationEngine, result: EvalResult) -> str: ...


def _is_flat_range(n) -> bool:
    return isinstance(n, Range) and isinstance(n.body, Symbol) and not n.name


def _is_flat_sequence(node) -> bool:
    """Sequence, все члены которой — «плоские» Range(Symbol, name=None)."""
    return (isinstance(node, Sequence)
            and all(_is_flat_range(m) for m in node.members))


# ---------- TextRenderer (не менялся) ----------

def format_counter(state: CounterState) -> str:
    node = state.node
    if isinstance(node, Track):
        return " > ".join(format_counter(c) for c in state.children)
    if isinstance(node, Symbol):
        return ""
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


# ---------- Подсветка текущей активной позиции (порт из Kotlin) ----------

def deepest_active_visible(state: CounterState) -> Optional[CounterState]:
    """Глубочайший «видимый» узел на активной ветке (тот, чей label — current).

    Спускается по ветке status ∈ {'active', 'infinite'}.
    * Symbol никогда не возвращается (у него нет собственного label'а).
    * Плоская Sequence возвращается сама — её «(cur/total)» и есть метка.
    * Для Range: если ребёнок не active/infinite, возвращаем сам Range;
      иначе идём в ребёнка, при неудаче откатываемся к Range.
    """
    def walk(s: CounterState) -> Optional[CounterState]:
        node = s.node

        if isinstance(node, Track):
            active = [c for c in s.children if c.status in ('active', 'infinite')]
            if len(active) == 1:
                return walk(active[0])
            return None

        if isinstance(node, Symbol):
            return None

        if isinstance(node, Sequence):
            if _is_flat_sequence(node):
                return s if s.status in ('active', 'infinite') else None
            active = [c for c in s.children if c.status in ('active', 'infinite')]
            if len(active) == 1:
                return walk(active[0])
            return None

        if isinstance(node, Range):
            if not s.children:
                return s if s.status in ('active', 'infinite') else None
            child = s.children[0]
            if child.status not in ('active', 'infinite'):
                return s if s.status in ('active', 'infinite') else None
            result = walk(child)
            if result is not None:
                return result
            return s if s.status in ('active', 'infinite') else None

        return None

    return walk(state)


class Span(NamedTuple):
    text: str
    highlight: bool     # этот спан — deepest_active_visible (current)
    status: str         # '' для пунктуации; иначе 'active'/'completed'/'not_started'/'infinite'


def format_counter_spans(state: CounterState) -> List[Span]:
    """Разбивает format_counter-вывод на спаны (текст, current?, status).

    Текст совпадает с format_counter(state) байт-в-байт.
    Ровно один спан помечен highlight=True — deepest_active_visible.
    Пунктуация (: / + / > / скобки) имеет status='' — она не красится.
    """
    deepest = deepest_active_visible(state)
    spans: List[Span] = []

    def emit(text: str, hl: bool, status: str) -> None:
        if text:
            spans.append(Span(text, hl, status))

    def walk(s: CounterState) -> None:
        node = s.node
        hl = (s is deepest)
        st = s.status

        if isinstance(node, Track):
            for idx, child in enumerate(s.children):
                if idx > 0:
                    emit(" > ", False, '')
                walk(child)

        elif isinstance(node, Symbol):
            pass

        elif isinstance(node, Sequence):
            if _is_flat_sequence(node):
                total = sum((m.count if m.count is not None else 1)
                            for m in node.members)
                cur = 0
                for child in s.children:
                    if child.status == 'completed':
                        cur += child.max_val or 0
                    elif child.status in ('active', 'infinite'):
                        if child.counter is not None:
                            cur += child.counter
                        break
                emit(f"({cur}/{total})", hl, st)
            else:
                has_nested = any(isinstance(c.node, Sequence)
                                 for c in s.children)
                if has_nested:
                    emit("(", False, '')
                for idx, child in enumerate(s.children):
                    if idx > 0:
                        emit(" + ", False, '')
                    walk(child)
                if has_nested:
                    emit(")", False, '')

        elif isinstance(node, Range):
            c, m = s.counter, s.max_val
            if s.status == 'not_started' and m is not None:
                c = 0
            if node.name and m == 1:
                label = f"{node.name}(0)" if s.status == 'active' else node.name
            elif m is None:
                label = f"{node.name}({c})" if node.name else f"({c})"
            else:
                label = f"{node.name}({c}/{m})" if node.name else f"({c}/{m})"
            emit(label, hl, st)
            if s.children:
                child = s.children[0]
                if format_counter(child):
                    emit(":", False, '')
                    walk(child)

    walk(state)
    return spans


# ---------- AnsiTextRenderer ----------

class AnsiTextRenderer:
    """ANSI-рендер: позиционное выделение (порт из Kotlin MainActivity).

        до текущей позиции    — зелёный         \\x1b[32m
        текущая позиция       — жирный зелёный  \\x1b[1;32m
        после текущей позиции — циановый        \\x1b[36m

    Цвет определяется ИСКЛЮЧИТЕЛЬНО позицией спана относительно
    deepest_active_visible — ровно как в Kotlin-версии, где
    fullColor/Bold/dimColor раздаются по индексам
    (idx < firstHighlight / span.highlight / idx > lastHighlight).

    Статус узла ('active' / 'completed' / 'not_started' / 'infinite')
    в ANSI-раскраске НЕ участвует. Он по-прежнему живёт в CounterState
    и экспортируется в JsonRenderer.

    Пунктуация (':', ' + ', ' > ', скобки): если COLOR_PUNCTUATION=True,
    красится по позиции как обычный спан (как в Kotlin — там пунктуация
    тоже получает fullColor/dimColor); если False — остаётся без стиля.
    """

    COLOR_PUNCTUATION = True

    BEFORE  = '\x1b[32m'       # зелёный        — до текущей позиции
    CURRENT = '\x1b[1;32m'     # жирный зелёный — текущая позиция
    AFTER   = '\x1b[36m'       # циановый       — после текущей позиции
    RESET   = '\x1b[0m'

    def render(self, engine, result) -> str:
        return "\n".join(self._track(t.state) for t in result.tracks)

    def _track(self, state: CounterState) -> str:
        spans = format_counter_spans(state)
        first_hl = next((i for i, s in enumerate(spans) if s.highlight), -1)

        if first_hl == -1:
            # нет активной позиции — рендерим всё как «до» (зелёный).
            # Валидные формулы сюда не попадают (deepest всегда находится),
            # но защищаемся на случай багов.
            return "".join(
                self._paint(s.text, self.BEFORE) if self._is_content(s)
                else s.text
                for s in spans
            )

        out: List[str] = []
        for i, span in enumerate(spans):
            if not self._is_content(span):
                out.append(span.text)
                continue
            if span.highlight:
                out.append(self._paint(span.text, self.CURRENT))
            elif i < first_hl:
                out.append(self._paint(span.text, self.BEFORE))
            else:
                out.append(self._paint(span.text, self.AFTER))
        return "".join(out)

    def _is_content(self, span: Span) -> bool:
        return self.COLOR_PUNCTUATION or bool(span.status)

    def _paint(self, text: str, color: str) -> str:
        return f"{color}{text}{self.RESET}"


# ---------- JsonRenderer ----------

class JsonRenderer:
    def render(self, engine, result) -> str:
        return json.dumps(self._serialize(engine, result),
                          ensure_ascii=False, indent=2)

    def _serialize(self, engine, result: EvalResult) -> dict:
        return {
            'ticks': result.ticks,
            'active_beads': result.active_beads,
            'active_leaves': [self._active_leaf_name(t.state)
                              for t in result.tracks],
            'beads': sorted(engine.get_all_bead_names()),
            'tracks': [self._track(t) for t in result.tracks],
        }

    def _track(self, t: TrackEval) -> dict:
        current = deepest_active_visible(t.state)
        return {
            'active_bead': t.active_bead,
            'state': self._state(t.state, current),
        }

    @staticmethod
    def _active_leaf_name(state: CounterState) -> Optional[str]:
        leaf = find_active_leaf(state)
        return leaf.name if leaf is not None else None

    def _state(self, s: CounterState,
               current: Optional[CounterState]) -> dict:
        return {
            'node_type': type(s.node).__name__,
            'name': getattr(s.node, 'name', None),
            'counter': s.counter,
            'max_val': s.max_val,
            'completing': s.completing,
            'status': s.status,
            'replacements': list(getattr(s.node, 'replacements', [])),
            'is_current': s is current,
            'children': [self._state(c, current) for c in s.children],
        }
