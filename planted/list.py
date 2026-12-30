import hashlib, json, pathlib
P = json.loads(pathlib.Path('planted/dump/projects.json').read_text('utf8')); out = []
for i, c in enumerate(json.loads(pathlib.Path('planted/cases.json').read_text('utf8'))):
    out.append(dict(number=i, os=c['os'], title=f'{c["name"]} {c["sections"].replace(",", " ")} {c["os"].split("-")[0]}', jars=c['name'] + '-' + hashlib.sha256(json.dumps(P[c['name']]['jars']).encode()).hexdigest()[:12]))
print(json.dumps(out))
