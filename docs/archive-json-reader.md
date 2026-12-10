# 归档 JSON 读取依赖

归档通过 [Gson 2.13.2](https://github.com/google/gson/tree/gson-parent-2.13.2) 的 `JsonReader` 严格流式读取。只使用流式接口，不使用反射反序列化；外层仍校验字节上限、UTF-8、内容哈希和消息归属。Gson 使用 [Apache-2.0](https://github.com/google/gson/blob/gson-parent-2.13.2/LICENSE)。
