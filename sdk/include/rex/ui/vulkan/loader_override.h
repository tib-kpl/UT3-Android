#pragma once

namespace rex::ui::vulkan {

// Android: a libvulkan handle opened by the app (for instance with a custom GPU driver) to use
// instead of dlopen("libvulkan.so"). Call before the first VulkanInstance::Create.
void SetLoaderHandleOverride(void* handle);

}  // namespace rex::ui::vulkan
