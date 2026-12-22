"""
Configuration module for Minecraft MCP Server.

Handles environment variable loading, debug mode setup, and server configuration.
"""

import os
import sys
from dataclasses import dataclass
from dotenv import dotenv_values


@dataclass
class ServerConfig:
    """Server configuration data."""
    base_url: str
    schematic_service_url: str
    starlark_service_url: str
    debug: bool
    script_dir: str
    spy_dir: str | None = None
    feedback_dir: str | None = None


def load_config() -> ServerConfig:
    """
    Load server configuration from environment variables and .env file.
    
    Returns:
        ServerConfig with base_url, debug mode, and script directory
    """
    # Get script directory
    script_dir = os.path.dirname(os.path.abspath(__file__))
    # Go up one level since we're now in minecraft_mcp/ subdirectory
    script_dir = os.path.dirname(script_dir)
    
    # Local default
    base_url = "http://localhost:7070"
    schematic_service_url = "http://localhost:7080"
    starlark_service_url = "http://localhost:7090"
    
    # Read from .env file in the mcp directory
    env_file = os.path.join(script_dir, ".env")
    config = {
        **dotenv_values(env_file),
        **os.environ
    }
    
    if "BASE_URL" in config:
        base_url = config["BASE_URL"]
    if "SCHEMATIC_SERVICE_URL" in config:
        schematic_service_url = config["SCHEMATIC_SERVICE_URL"]
    if "STARLARK_SERVICE_URL" in config:
        starlark_service_url = config["STARLARK_SERVICE_URL"]

    # Spy mode: tool call events for the minecraft-spy viewer (off when unset or empty)
    spy_dir = config.get("SPY_DIR") or None
    if spy_dir and not os.path.isabs(spy_dir):
        spy_dir = os.path.normpath(os.path.join(script_dir, spy_dir))

    # Agent feedback log (send_feedback): default <repo>/feedback-data, off when set empty
    feedback_dir = config.get("FEEDBACK_DIR", "../feedback-data") or None
    if feedback_dir and not os.path.isabs(feedback_dir):
        feedback_dir = os.path.normpath(os.path.join(script_dir, feedback_dir))

    # Check DEBUG mode
    debug = bool(os.getenv('DEBUG'))
    
    return ServerConfig(
        base_url=base_url,
        schematic_service_url=schematic_service_url,
        starlark_service_url=starlark_service_url,
        debug=debug,
        script_dir=script_dir,
        spy_dir=spy_dir,
        feedback_dir=feedback_dir,
    )


def setup_debug_mode():
    """
    Set up debugpy if DEBUG environment variable is set.
    
    Prints debug information to stderr for Claude Desktop compatibility.
    """
    if os.getenv('DEBUG'):
        try:
            import debugpy
            debugpy.listen(("localhost", 5678))
            print("Debugger listening on port 5678", file=sys.stderr)
            print("Attach your debugger now or set breakpoints and continue", file=sys.stderr)
            # Uncomment the next line if you want to wait for debugger to attach
            # debugpy.wait_for_client()
        except ImportError:
            print("debugpy not installed. Install with: pip install debugpy", file=sys.stderr)


# Export the configuration for backward compatibility
_config = load_config()
BASE_URL = _config.base_url
SCHEMATIC_SERVICE_URL = _config.schematic_service_url
STARLARK_SERVICE_URL = _config.starlark_service_url
SCRIPT_DIR = _config.script_dir
DEBUG = _config.debug
