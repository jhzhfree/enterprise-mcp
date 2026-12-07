"""Run read-only discovery or call MCP methods from a Python environment."""

import argparse
import json
import os
from pathlib import Path
import re
import sys

from . import EnterpriseMcpClient, McpError, resolve_connection_profile
from .client import MAX_REQUEST_BYTES
from .discovery import compare_discovery, discovery_pages, expected_discovery, read_local_json
from .profile import VERSIONS, endpoint_url

_LIST_COMMANDS = ("list-tools", "list-resources", "list-templates", "list-prompts")
_TARGET_COMMANDS = ("call", "read-resource", "get-prompt")


def _connection(args):
    endpoint = os.environ.get("EMP_MCP_ENDPOINT")
    protocol = args.protocol
    if args.profile is not None:
        document = read_local_json(args.profile, "connection profile")
        options = resolve_connection_profile(document, protocol=protocol or "legacy", origin=args.origin)
        if endpoint is not None and endpoint_url(endpoint) != options["endpoint"]:
            raise ValueError("EMP_MCP_ENDPOINT differs from the selected connection profile endpoint.")
        endpoint, protocol = options["endpoint"], options["protocol"]
    elif args.origin is not None:
        raise ValueError("Use --origin with a connection profile.")
    if endpoint is None:
        raise ValueError("Set EMP_MCP_ENDPOINT or choose a connection profile.")
    return EnterpriseMcpClient(endpoint, protocol=protocol, token=os.environ.get("EMP_AGENT_KEY"),
                               ca_file=args.ca_file, timeout=args.timeout)


def _diagnostic(error):
    if not isinstance(error, McpError):
        return {"code": "CONFIGURATION", "message": str(error)}
    fields = {"code": error.code, "message": str(error), "httpStatus": error.status,
              "problemCode": error.problem_code, "rpcCode": error.rpc_code, "requestId": error.request_id}
    return {key: value for key, value in fields.items() if value is not None}


def _check(args):
    report = {"ok": False, "stage": "configuration"}
    try:
        if args.expect_tool is not None and args.expect_discovery is not None:
            raise ValueError("Choose either --expect-tool or --expect-discovery.")
        if args.expect_tool is not None and not re.fullmatch(r"[a-z][a-z0-9_]{1,63}", args.expect_tool):
            raise ValueError("Set a valid MCP tool name for --expect-tool.")
        expectation = None
        if args.expect_discovery is not None:
            expectation = expected_discovery(read_local_json(args.expect_discovery, "discovery expectation"))
        client = _connection(args)
        report.update(protocol=client.protocol, stage="connection")
        report["discovery"] = client.connect()
        report["stage"] = "discovery"
        if expectation is not None:
            matches, differences, checked_pages = compare_discovery(client, expectation)
            report.update(differences=differences, checkedPages=checked_pages)
            if not matches:
                report.update(stage="visibility", error={"code": "DISCOVERY_MISMATCH",
                                                          "message": "Discovered capability keys differ from the expectation."})
        else:
            for number, page in enumerate(discovery_pages(client.list_tools, "tools"), 1):
                report.setdefault("tools", page)
                report["checkedPages"] = number
                visible = any(isinstance(tool, dict) and tool.get("name") == args.expect_tool for tool in page["tools"])
                if args.expect_tool is None or visible:
                    break
            if args.expect_tool is not None:
                report["expectedTool"] = {"name": args.expect_tool, "visible": visible}
                if not visible:
                    report.update(stage="tool", error={"code": "TOOL_NOT_VISIBLE",
                                                       "message": "The selected Agent cannot discover the expected tool."})
        if "error" not in report:
            report.update(ok=True, stage="complete")
    except (McpError, ValueError) as error:
        report["error"] = _diagnostic(error)
    print(json.dumps(report, indent=2))
    return 0 if report["ok"] else 1


def _arguments():
    if sys.stdin.isatty():
        return {}
    source = sys.stdin.buffer.read(MAX_REQUEST_BYTES + 1)
    if len(source) > MAX_REQUEST_BYTES:
        raise ValueError("The arguments exceed the MCP request size limit.")
    try:
        value = json.loads(source.decode("utf-8")) if source.strip() else {}
    except (ValueError, RecursionError):
        raise ValueError("Tool or prompt arguments must be a JSON object.") from None
    if not isinstance(value, dict):
        raise ValueError("Tool or prompt arguments must be a JSON object.")
    return value


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Connect to Enterprise MCP Publisher. Set EMP_AGENT_KEY in the process environment.",
        epilog="Use --profile with a downloaded connection profile, or set EMP_MCP_ENDPOINT. "
               "Pipe a JSON object to call or get-prompt. List commands accept an optional page cursor.",
    )
    parser.add_argument("command", choices=("check", *_LIST_COMMANDS, *_TARGET_COMMANDS), nargs="?")
    parser.add_argument("value", nargs="?", help="Tool name, resource URI, prompt name, or list cursor.")
    parser.add_argument("--profile", type=Path)
    parser.add_argument("--protocol", choices=VERSIONS)
    parser.add_argument("--origin")
    parser.add_argument("--ca-file", type=Path, help="PEM CA file to add to the system trust store for this connection.")
    parser.add_argument("--timeout", type=float, default=8, help="Socket timeout in seconds (default: 8).")
    parser.add_argument("--expect-tool", help="Expected tool name for the check command.")
    parser.add_argument("--expect-discovery", type=Path, help="JSON expectation for all capability lists in check.")
    args = parser.parse_intermixed_args(argv)
    if args.command is None:
        parser.print_help()
        return 0
    if args.command == "check":
        if args.value is not None:
            parser.error("check accepts no positional value.")
        return _check(args)
    if args.expect_tool is not None:
        parser.error("Use --expect-tool only with check.")
    if args.expect_discovery is not None:
        parser.error("Use --expect-discovery only with check.")
    if args.command in _TARGET_COMMANDS and not args.value:
        parser.error(f"Supply the target for {args.command}.")
    try:
        client = _connection(args)
        list_commands = {
            "list-tools": client.list_tools, "list-resources": client.list_resources,
            "list-templates": client.list_resource_templates, "list-prompts": client.list_prompts,
        }
        if args.command in list_commands:
            result = list_commands[args.command](cursor=args.value)
        elif args.command == "call":
            result = client.call_tool(args.value, _arguments())
        elif args.command == "read-resource":
            result = client.read_resource(args.value)
        else:
            result = client.get_prompt(args.value, _arguments())
    except (McpError, ValueError) as error:
        print(json.dumps(_diagnostic(error)), file=sys.stderr)
        return 1
    print(json.dumps(result, indent=2))
    return 1 if args.command == "call" and result.get("isError") is True else 0


if __name__ == "__main__":
    raise SystemExit(main())
