import sys

OPEN = '([{'
CLOSE = ')]}'
PAIRS = {')': '(', ']': '[', '}': '{'}


def strip_code(text):
    """Blank out strings, chars, line comments and block comments, keeping offsets."""
    out = []
    i = 0
    n = len(text)
    state = 'code'
    while i < n:
        c = text[i]
        if state == 'code':
            if c == '/' and i + 1 < n and text[i + 1] == '/':
                state = 'line'
                out.append('  ')
                i += 2
                continue
            if c == '/' and i + 1 < n and text[i + 1] == '*':
                state = 'block'
                out.append('  ')
                i += 2
                continue
            if c == '"':
                state = 'string'
                out.append(' ')
                i += 1
                continue
            if c == "'":
                state = 'char'
                out.append(' ')
                i += 1
                continue
            out.append(c)
            i += 1
        elif state == 'line':
            if c == '\n':
                state = 'code'
                out.append('\n')
            else:
                out.append(' ')
            i += 1
        elif state == 'block':
            if c == '*' and i + 1 < n and text[i + 1] == '/':
                state = 'code'
                out.append('  ')
                i += 2
                continue
            out.append('\n' if c == '\n' else ' ')
            i += 1
        elif state in ('string', 'char'):
            if c == '\\':
                out.append('  ')
                i += 2
                continue
            if (state == 'string' and c == '"') or (state == 'char' and c == "'"):
                state = 'code'
            out.append('\n' if c == '\n' else ' ')
            i += 1
    return ''.join(out)


def check(path):
    text = open(path, encoding='utf-8').read()
    code = strip_code(text)
    stack = []
    for i, c in enumerate(code):
        if c in OPEN:
            stack.append((c, i))
        elif c in CLOSE:
            if not stack:
                line = code[:i].count('\n') + 1
                print('%s:%d unmatched %r' % (path, line, c))
                return False
            top, at = stack.pop()
            if top != PAIRS[c]:
                line = code[:i].count('\n') + 1
                print('%s:%d %r closes %r opened at line %d'
                      % (path, line, c, top, code[:at].count('\n') + 1))
                return False
    if stack:
        top, at = stack[-1]
        line = code[:at].count('\n') + 1
        print('%s:%d unclosed %r' % (path, line, top))
        return False
    return True


ok = True
for path in sys.argv[1:]:
    if not check(path):
        ok = False
print('balanced' if ok else 'UNBALANCED')
sys.exit(0 if ok else 1)
