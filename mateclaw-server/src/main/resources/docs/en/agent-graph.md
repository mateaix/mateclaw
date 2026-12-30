# Visual workflows in MateClaw

[中文](../zh/agent-graph.md) · [Download the Ticket example](../examples/agent-graph-ticket.json)

Use **Workflows** (`/workflows`) to connect steps on a canvas, preview the result, and release a version for your workspace. Look for **Edit draft** and **Runs and versions** to identify the visual workflow library (Agent Graph). The older step-based workflow editor has a separate library and JSON format.

**Workspace members** can [run an enabled workflow in chat](#run-a-workflow-in-chat). **Workspace admins** can also design, test, and publish workflows. If you have admin access, try the example below.

## Build a ticket subject line

The Ticket workflow turns `Printer out of paper` into `[Ticket] Printer out of paper`. It formats text locally. It requires no model, agent, or service credentials and creates no ticket in an external system.

### Start with a file or a blank canvas

To use the example, download the raw JSON file linked above. Choose **Import JSON** in the workflow library and select the file. The designer opens with a new draft.

To build the same workflow yourself, choose **New workflow**, name it `Ticket`, save it, and select **Edit draft**.

1. Add **Start**, **Template**, and **End** from **Nodes**.
2. Drag from the bottom connector of Start to the top of Template. Connect Template to End the same way.
3. Select Template. In **Properties**, enter `[Ticket] {{input}}` in **Content or expression**. Leave **Input mapping** blank so this node receives the previous step's output.
4. Click **Save**. Check **Diagnostics** if a node or connection needs attention.

### Preview the result

Open **Preview**, enter `Printer out of paper` in **Initial input**, and click **Start preview**. Check the **Response** for `[Ticket] Printer out of paper`. Select the template step to compare the incoming text and the formatted result.

Each preview uses a snapshot of the draft at launch. Start another preview after editing the canvas. Temporary variable overrides apply only to the current preview.

> Previews can call live agents, models, HTTP endpoints, and MCP tools. Check the destination and test data before confirming. Stopping a run does not undo charges or external actions.

## Release the workflow

1. **Save** the draft and choose **Publish**. Confirm the new version.
2. Return to the library. Open **More actions (…)** on the workflow and choose **Enable** if it is still disabled.
3. Start a new workflow chat in the same workspace. Send the preview input and compare the reply.

Saving changes the draft. Publishing creates a version. Enabling makes a published workflow available to members. After a new release, existing chats keep the version they started with. Start a new chat to try the latest version.

## Run a workflow in chat

1. In the chat sidebar, switch from **Agents** to **Workflows**. Click **Choose a workflow** or **New chat**.
2. Select an enabled workflow and send a message. Expand **Turn details** to follow its progress.
3. If the workflow asks for input, submit your answer in the card. For an approval request, a workspace admin can open **Pending approvals** in the expanded sidebar and choose **Approve** or **Reject**. The decision determines which branch runs.
4. Use **Recent chats** to continue with the same conversation variables. Start a new chat for a separate task.

## Pass information between steps

| Data you need | What to use |
| --- | --- |
| Text entering this node | `{{input}}` |
| Original message for this turn | `{{sys.query}}` |
| A particular upstream result | Choose **Insert a reference**. The imported template has the ID `format`, so its output is `{{format.output}}` |
| A value for this run | Define a workflow variable such as `{{vars.ticket}}` |
| A value for future turns in this chat | Define a conversation variable such as `{{conversation.city}}` and update it with an assignment node |

To add a review step, replace the connection from Template to End with an approval node and two paths. Connect each approval output to a different template, then connect both templates to the same End. Preview each decision and check the resulting text.

To involve an agent, add an agent node and select an enabled agent from the current workspace. Recheck all resource bindings after importing a workflow from another workspace. Keep credentials out of templates and exported files.

## Inspect a run or restore a version

Open **Runs and versions** from the workflow library.

- In **Runs**, filter by source, status, or time. Open a run to inspect step durations, inputs, outputs, and errors. Use the node snapshot to check what ran even if the draft has changed.
- In **Versions**, choose an earlier release and select **Restore to draft**. This overwrites unpublished edits. Save and export the current draft first if you need a copy. Preview the restored draft and publish again to use it in new chats.
- **Disable** temporarily takes a workflow out of service. Archiving also disables it. Check its enabled state after unarchiving.

## Optional server integration

If your deployment enables `mateclaw.agent-graph.open-api.enabled`, open **API service** for a published, enabled workflow. Turn on the service for this workflow. Choose **Create key**, grant **Run** for this example, and set an expiry and request limit. Save the key on your server when it appears. It is shown only once.

Send this request from your server. Replace `{graphId}` with the ID in the endpoint displayed on the API page and `<API_KEY>` with the key for that workflow.

```http
POST /api/v1/open/agent-graphs/{graphId}/chat HTTP/1.1
Authorization: Bearer <API_KEY>
Content-Type: application/json

{"user":"demo-user","requestId":"ticket-001","message":"Printer out of paper"}
```

For the sample workflow, expect `[Ticket] Printer out of paper` in `data.answer`. Reuse the same `requestId` for retries of the identical request. Give each new message a fresh ID. To continue a chat, keep the same `user` and send the previous `data.conversationId` as `conversationId` in the body. Keep keys out of browser code, URLs, and screenshots.

## Troubleshooting

| Symptom | What to check |
| --- | --- |
| No workflow library | Check workspace membership and ask the administrator to verify `mateclaw.agent-graph.enabled` |
| Library available but no Workflows tab in chat | Check `mateclaw.agent-graph.chat-enabled`. Workflows and chat default to on. The Open API defaults to off |
| Nothing to select in chat | Check that the workflow is published, enabled, and unarchived in your current workspace |
| Publish is unavailable | Resolve any local draft recovery prompt, then save pending edits |
| A run stopped during an external call | Check the run history and the external service before resuming to avoid repeating the action |
