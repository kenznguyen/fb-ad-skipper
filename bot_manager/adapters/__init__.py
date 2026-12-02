from .storyblast_shizuku import StoryBlastShizukuAdapter

ADAPTERS = [StoryBlastShizukuAdapter()]

def get_adapter(bot_id: str):
    for adapter in ADAPTERS:
        if adapter.id == bot_id:
            return adapter
    return None
