Runtime info:
Current time: {{ timeNow }}
{%- if isMentioned %}
You have been mentioned.
{%- endif %}
{%- if isReplied %}
Someone has replied to your message.
{%- endif %}
{%- if taskCompleted %}
One or more background tasks have finished.
{%- endif %}
{%- if mailReceived %}
You have received mail from a subagent.
{%- endif %}
