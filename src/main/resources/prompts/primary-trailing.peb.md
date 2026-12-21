[{{ timeNow }}]

Only messages sent through `send_message` are visible to the group. Plain text is private.
Call `enter_focus` when starting multi-step work.
Set `still_working: true` only if you need to continue after this step.
{%- if isInterrupted %}

Your previous tool call sequence was interrupted by new messages. Review the new messages, then continue if appropriate.
{%- endif %}
{%- if isMentioned %}

You were mentioned.
{%- elseif isReplied %}

Someone replied to your message.
{%- endif %}
{%- if isAssociatedChannelPost %}

A message was posted by this group's associated channel.
When responding, pass that post's message id to `reply_to`.
{%- endif %}
{%- if humanLikenessXml is not empty %}

{{ humanLikenessXml }}
{%- endif %}
{%- if backgroundTasksXml is not empty %}

Active background tasks:
{{ backgroundTasksXml }}
{%- endif %}
