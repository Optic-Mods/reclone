import sys

path = sys.argv[1]
s = open(path, encoding='utf-8').read()
i = 0
line = 1
n = len(s)
state = 'code'
depth = 0
issues = []
while i < n:
    c = s[i]
    if c == '\n':
        line += 1
    if state == 'code':
        if s.startswith('//', i):
            j = s.find('\n', i)
            i = n if j < 0 else j
            continue
        if s.startswith('/*', i):
            state = 'block'
            start = line
            i += 2
            continue
        if c == '"':
            state = 'str'
            i += 1
            continue
        if c == "'":
            state = 'chr'
            i += 1
            continue
        if c == '{':
            depth += 1
        elif c == '}':
            depth -= 1
            if depth < 0:
                issues.append('unbalanced } at line %d' % line)
                depth = 0
    elif state == 'block':
        if s.startswith('*/', i):
            state = 'code'
            i += 2
            continue
    elif state == 'str':
        if c == '\\':
            i += 2
            continue
        if c == '"':
            state = 'code'
    elif state == 'chr':
        if c == '\\':
            i += 2
            continue
        if c == "'":
            state = 'code'
    i += 1

print('file end state=%s line=%d depth=%d' % (state, line, depth))
for issue in issues[:20]:
    print(issue)
