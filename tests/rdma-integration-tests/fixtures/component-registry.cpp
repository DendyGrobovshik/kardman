#include <hermes/hermes.h>
#include "RdmaBlocks.h"
#include "RdmaComponents.h"
#include "RdmaHostArgs.h"
#include "RdmaRendezvous.h"
#include <cassert>
#include <cstdio>

using namespace facebook;
using namespace facebook::rdma;

namespace {
int notifications = 0;
RdmaExceptionInfo reported;
std::string reportedOwner;
}

// This single-threaded fixture already runs on the Hermes thread. The production block
// registry can dispose released functions immediately. Compose notifications are counted.
namespace facebook::rdma {
void rdmaPostJs(JsTask task) { task(); }
void rdmaNotifyComponentsChanged() { ++notifications; }
void rdmaUncaughtException(const RdmaExceptionInfo& error, const std::string& owner) {
    reported = error;
    reportedOwner = owner;
}
}

int main() {
    auto engine = facebook::hermes::makeHermesRuntime();
    auto& rt = *engine;
    jsi::Value actual[] = {jsi::Value::null(), jsi::Value::undefined(), jsi::Value(0)};
    const RdmaHostArgs args(rt, actual, 3, 0);
    assert(args[0].isNull() && !args[0].isUndefined() && args[1].isUndefined());
    assert(args[2].getNumber() == 0 && args[3].isUndefined());
    const RdmaHostArgs none(rt, nullptr, 0, 0);
    assert(none[0].isUndefined());

    jsi::Object rdma(rt);
    rdmaInstallComponentFunctions(rt, rdma);
    rt.global().setProperty(rt, "RDMA", std::move(rdma));

    auto eval = [&](const std::string& code) {
        rdmaBeginComponentBundle();
        rt.evaluateJavaScript(std::make_shared<jsi::StringBuffer>(code), "component-fixture.js");
    };

    // A previous bundle without declarePlugin still identifies its owner at registration.
    rdmaBeginComponentUpdate();
    eval("var f = function () { return 17; };"
         "RDMA.registerComponent('a:one/main', '', f, 'a:one');"
         "RDMA.registerComponent('a:one/removed', '', f, 'a:one')");
    eval("RDMA.registerComponent('b:two/main', '', f, 'b:two')");
    assert(!rdmaComponentBlock("a:one/main"));
    rdmaFinishComponentUpdate(true);
    const auto first = rdmaComponentBlock("a:one/main");
    const auto unrelated = rdmaComponentBlock("b:two/main");
    assert(notifications == 1 && first && unrelated && rdmaComponentBlock("a:one/removed"));

    // Arity is immutable for an existing composition, including when the next bundle
    // reuses precisely the same JS function object for a different component signature.
    rdmaBlockRetain(first);
    rdmaBeginComponentUpdate();
    eval("RDMA.declarePlugin('a:one');"
         "RDMA.registerComponent('a:one/main', 'kotlin.Int', f, 'a:one')");
    assert(rdmaComponentBlock("a:one/main") == first && rdmaComponentBlock("a:one/removed"));
    rdmaFinishComponentUpdate(true);
    const auto second = rdmaComponentBlock("a:one/main");
    assert(notifications == 2 && second && second != first && !rdmaComponentBlock("a:one/removed"));
    assert(rdmaComponentBlock("b:two/main") == unrelated && rdmaBlockParamDescs(first).empty());
    assert(rdmaBlockParamDescs(second).size() == 1 && rdmaBlockGet(first)->call(rt).getNumber() == 17);
    assert(!rdmaCheckComponentArity(first, 0, 1) && reportedOwner == "a:one");
    assert(reported.message == "RDMA component a:one/main expects 0 argument(s), received 1");
    assert(!rdmaCheckComponentArity(second, 1, 0) && rdmaCheckComponentArity(second, 1, 1));

    // Several bundles are one activation. An error after partial registration rolls back all
    // staged names, while the existing blocks remain callable and no notification is emitted.
    rdmaBeginComponentUpdate();
    try {
        eval("RDMA.declarePlugin('a:one'); RDMA.registerComponent('a:one/new', '', f, 'a:one')");
        eval("RDMA.declarePlugin('b:two'); throw Error('incomplete update')");
        return 1;
    } catch (const jsi::JSError&) {
        rdmaFinishComponentUpdate(false);
    }
    assert(notifications == 2 && !rdmaComponentBlock("a:one/new"));
    assert(rdmaComponentBlock("a:one/main") == second && rdmaComponentBlock("b:two/main") == unrelated);
    assert(rdmaBlockGet(second)->call(rt).getNumber() == 17);
    rdmaBlockRelease(first);

    rdmaBeginComponentUpdate();
    eval("RDMA.declarePlugin('a:one')");
    rdmaFinishComponentUpdate(true);
    assert(notifications == 3 && !rdmaComponentBlock("a:one/main") && rdmaComponentBlock("b:two/main"));
    rdmaBeginComponentUpdate();
    eval("RDMA.declarePlugin('b:two')");
    rdmaFinishComponentUpdate(true);
    assert(rdmaBlockCount() == 0);
    std::puts("COMPONENT_REGISTRY: OK");
}
