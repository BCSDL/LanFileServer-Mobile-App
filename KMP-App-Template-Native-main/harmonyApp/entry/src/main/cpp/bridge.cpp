#include <napi/native_api.h>
#include <string>
#include "liblanpolicy_api.h"

namespace {
bool ReadString(napi_env env, napi_value input, std::string &out)
{
    size_t size = 0;
    if (napi_get_value_string_utf8(env, input, nullptr, 0, &size) != napi_ok || size > 64 * 1024) {
        return false;
    }
    out.resize(size);
    return napi_get_value_string_utf8(env, input, out.data(), size + 1, &size) == napi_ok &&
           out.find('\0') == std::string::npos;
}

template <size_t Count>
napi_value Parse(napi_env env, napi_callback_info info)
{
    size_t argc = Count;
    napi_value args[Count];
    std::string input[Count];
    if (napi_get_cb_info(env, info, &argc, args, nullptr, nullptr) != napi_ok || argc != Count) {
        napi_throw_type_error(env, nullptr, "Invalid argument count");
        return nullptr;
    }
    for (size_t i = 0; i < Count; i++) {
        if (!ReadString(env, args[i], input[i])) {
            napi_throw_type_error(env, nullptr, "Invalid protocol input");
            return nullptr;
        }
    }
    auto *symbols = liblanpolicy_symbols();
    auto &api = symbols->kotlin.root.lanfile;
    const char *value;
    if constexpr (Count == 1) {
        value = api.readTicket(input[0].c_str());
    } else {
        value = api.approvedToken(input[0].c_str(), input[1].c_str(), input[2].c_str());
    }
    napi_value result = nullptr;
    napi_create_string_utf8(env, value, NAPI_AUTO_LENGTH, &result);
    symbols->DisposeString(value);
    return result;
}

napi_value Status(napi_env env, napi_callback_info info)
{
    size_t argc = 1;
    napi_value input;
    int32_t status;
    if (napi_get_cb_info(env, info, &argc, &input, nullptr, nullptr) != napi_ok || argc != 1 ||
        napi_get_value_int32(env, input, &status) != napi_ok) {
        napi_throw_type_error(env, nullptr, "Expected HTTP status");
        return nullptr;
    }
    napi_value result = nullptr;
    napi_create_int32(env, liblanpolicy_symbols()->kotlin.root.lanfile.authorizationStatus(status), &result);
    return result;
}

napi_value Init(napi_env env, napi_value exports)
{
    const napi_property_descriptor methods[] = {
        {"readTicket", nullptr, Parse<1>, nullptr, nullptr, nullptr, napi_default, nullptr},
        {"approvedToken", nullptr, Parse<3>, nullptr, nullptr, nullptr, napi_default, nullptr},
        {"authorizationStatus", nullptr, Status, nullptr, nullptr, nullptr, napi_default, nullptr}
    };
    napi_define_properties(env, exports, sizeof(methods) / sizeof(methods[0]), methods);
    return exports;
}

napi_module module = {1, 0, nullptr, Init, "lanbridge", nullptr, {nullptr}};
}

extern "C" __attribute__((constructor)) void RegisterLanBridge()
{
    napi_module_register(&module);
}
