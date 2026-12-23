Skills roots:
{%- for root in skillsRoots %}
- {{ root }}
{%- endfor %}
{%- for skill in skills %}
- {{ skill.name }}: {{ skill.description }} (file: {{ skill.path }})
{%- endfor %}
