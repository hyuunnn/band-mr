package com.bandmr.app.data

/** GPU 가속을 켰을 때 분리에 쓰는 방식. 자동으로 바꾸지 않고 사용자가 설정에서 고른다. */
enum class GpuMethod(val id: String, val label: String, val description: String) {
    VULKAN("vulkan", "Vulkan", "모든 분리 모델을 GPU로 분리해요"),
    OPENCL("opencl", "OpenCL", "퀄컴 기기에서 BS-Roformer를 더 빠르게 분리해요. 다른 모델은 OpenCL로 분리할 수 없어요");

    companion object {
        fun fromId(id: String?): GpuMethod = entries.firstOrNull { it.id == id } ?: VULKAN
    }
}
