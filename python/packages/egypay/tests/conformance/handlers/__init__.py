"""Operation handlers, one module per area. Every module here is imported by
``vectors.load_handlers()``; a module defines ``HANDLERS = {operation: handler}`` or calls
``register_handlers`` / ``register_funcs`` when imported. Add a module, never edit a shared list."""
