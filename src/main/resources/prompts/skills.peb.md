Skills root: {{ skillsRoot }}
{%- for skill in skills %}
- {{ skill.name }}: {{ skill.description }} (file: {{ skill.path }})
{%- endfor %}