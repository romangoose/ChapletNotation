# Any copyright is dedicated to the Public Domain.
# https://creativecommons.org/publicdomain/zero/1.0/

import argparse
from .engine import NotationEngine
from .render import TextRenderer, AnsiTextRenderer, JsonRenderer


RENDERERS = {
    'text': TextRenderer,
    'ansi': AnsiTextRenderer,
    'json': JsonRenderer,
}


HELP_TICK = "Tick (number | n=new notation | r=renderer | q=quit): "
HELP_NOTATION = "Notation (r=renderer | q=quit): "


def _choose_renderer(current: str) -> str:
    names = sorted(RENDERERS.keys())
    print("Available renderers: " + ", ".join(names))
    try:
        choice = input(f"Renderer [{current}]: ").strip().lower()
    except EOFError:
        return current
    if not choice:
        return current
    if choice not in RENDERERS:
        print(f"Unknown renderer {choice!r}, keeping {current!r}.")
        return current
    return choice


def _print_result(engine, result, renderer_name: str):
    renderer = RENDERERS[renderer_name]()
    if renderer_name == 'json':
        # JSON уже содержит active_beads, ticks, beads и дерево состояний
        print(renderer.render(engine, result))
        return
    beads = result.active_beads
    print(f"  Symbols: {', '.join(b or 'None' for b in beads)}")
    for i, line in enumerate(renderer.render(engine, result).split('\n')):
        print(f"  Track {i+1}: {line}")


def main(argv=None):
    parser = argparse.ArgumentParser(
        description="Chaplet Notation interactive demo",
    )
    parser.add_argument(
        '-r', '--renderer',
        choices=sorted(RENDERERS.keys()),
        default='text',
        help="Initial renderer: text (default), ansi, json",
    )
    args = parser.parse_args(argv)

    renderer_name = args.renderer
    print(f"Chaplet Notation Parser (renderer: {renderer_name})")
    print("Type 'r' to switch renderer, 'q' to quit.\n")

    while True:
        # ---- выбор нотации ----
        try:
            formula = input(HELP_NOTATION).strip()
        except EOFError:
            break

        if formula == 'q':
            break
        if formula == 'r':
            renderer_name = _choose_renderer(renderer_name)
            continue
        if not formula:
            continue

        try:
            engine = NotationEngine(formula)
        except Exception as e:
            print(f"Parse error: {e}")
            continue

        print(f"Beads: {sorted(engine.get_all_bead_names())}")

        # ---- работа с тиками ----
        while True:
            try:
                tick_str = input(HELP_TICK).strip()
            except EOFError:
                return

            if tick_str == 'q':
                return
            if tick_str == 'n':
                break
            if tick_str == 'r':
                renderer_name = _choose_renderer(renderer_name)
                continue

            try:
                tick = int(tick_str)
            except ValueError:
                print("Invalid integer.")
                continue

            result = engine.evaluate(tick)
            _print_result(engine, result, renderer_name)
