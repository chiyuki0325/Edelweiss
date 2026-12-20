{%- set m = modelName | lower -%}
{% include "primary-naturalness/shared.peb.md" %}
{%- if m contains "deepseek" %}

{% include "primary-naturalness/deepseek.peb.md" %}
{%- elseif m contains "gemini" %}

{% include "primary-naturalness/gemini.peb.md" %}
{%- elseif m contains "claude" or m contains "opus" or m contains "sonnet" or m contains "haiku" or m contains "fable" %}

{% include "primary-naturalness/claude.peb.md" %}
{%- elseif m contains "gpt" %}

{% include "primary-naturalness/gpt.peb.md" %}
{%- elseif m contains "kimi" %}

{% include "primary-naturalness/kimi.peb.md" %}
{%- elseif m contains "minimax" %}

{% include "primary-naturalness/minimax.peb.md" %}
{%- elseif m contains "glm" %}

{% include "primary-naturalness/glm.peb.md" %}
{%- endif %}
