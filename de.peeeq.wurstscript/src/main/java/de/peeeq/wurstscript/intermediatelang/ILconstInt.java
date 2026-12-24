package de.peeeq.wurstscript.intermediatelang;

import de.peeeq.wurstscript.WurstOperator;

import de.peeeq.wurstscript.types.WurstType;
import de.peeeq.wurstscript.types.WurstTypeInt;
import org.eclipse.jdt.annotation.Nullable;

import java.util.Objects;

public class ILconstInt extends ILconstAbstract implements ILconstNum {

    private final int val;
    private final @Nullable ILconstObject referencedObject;

    public ILconstInt(int intVal) {
        this.val = intVal;
        this.referencedObject = null;
    }

    private ILconstInt(ILconstObject object) {
        this.val = object.getObjectId();
        this.referencedObject = object;
    }

    /** Keep the source of a class id through copies and erased generic calls. Arithmetic produces plain ints. */
    public static ILconstInt objectId(ILconstObject object) {
        return new ILconstInt(object);
    }

    public @Nullable ILconstObject getReferencedObject() {
        return referencedObject;
    }


    @Override
    public String print() {
        return val + "";
    }

    public WurstType getType() {
        return WurstTypeInt.instance();
    }

    @Override
    public ILconstNum negate() {
        return create(-val);
    }

    public static ILconstInt create(int i) {
        return new ILconstInt(i);
    }


    @Override
    public ILconstNum add(ILconstAddable other) {
        if (other instanceof ILconstInt iLconstInt) {
            return create(val + iLconstInt.getVal());
        } else if (other instanceof ILconstReal iLconstReal) {
            return ILconstReal.create(val + iLconstReal.getVal());
        } else {
            throw new Error();
        }
    }

    @Override
    public ILconstNum sub(ILconstNum other) {
        if (other instanceof ILconstInt iLconstInt) {
            return create(val - iLconstInt.getVal());
        } else if (other instanceof ILconstReal iLconstReal) {
            return ILconstReal.create(val - iLconstReal.getVal());
        } else {
            throw new Error();
        }
    }

    @Override
    public ILconstNum mul(ILconstNum other) {
        if (other instanceof ILconstInt iLconstInt) {
            return create(val * iLconstInt.getVal());
        } else if (other instanceof ILconstReal iLconstReal) {
            return ILconstReal.create(val * iLconstReal.getVal());
        } else {
            throw new Error();
        }
    }

    @Override
    public ILconstNum div(ILconstNum other) {
        if (other instanceof ILconstInt iLconstInt) {
            return create(val / iLconstInt.getVal());
        } else if (other instanceof ILconstReal iLconstReal) {
            return ILconstReal.create(WurstOperator.divideReal(val, iLconstReal.getVal()));
        } else {
            throw new Error();
        }
    }


    public int getVal() {
        return val;
    }


    @Override
    public ILconstBool less(ILconstNum other) {
        if (other instanceof ILconstInt iLconstInt) {
            return ILconstBool.instance(val < iLconstInt.getVal());
        } else if (other instanceof ILconstReal iLconstReal) {
            return ILconstBool.instance(val < iLconstReal.getVal());
        } else {
            throw new Error();
        }
    }


    @Override
    public ILconstBool lessEq(ILconstNum other) {
        if (other instanceof ILconstInt iLconstInt) {
            return ILconstBool.instance(val <= iLconstInt.getVal());
        } else if (other instanceof ILconstReal iLconstReal) {
            return ILconstBool.instance(val <= iLconstReal.getVal());
        } else {
            throw new Error();
        }
    }


    @Override
    public ILconstBool greater(ILconstNum other) {
        if (other instanceof ILconstInt iLconstInt) {
            return ILconstBool.instance(val > iLconstInt.getVal());
        } else if (other instanceof ILconstReal iLconstReal) {
            return ILconstBool.instance(val > iLconstReal.getVal());
        } else {
            throw new Error();
        }
    }


    @Override
    public ILconstBool greaterEq(ILconstNum other) {
        if (other instanceof ILconstInt iLconstInt) {
            return ILconstBool.instance(val >= iLconstInt.getVal());
        } else if (other instanceof ILconstReal iLconstReal) {
            return ILconstBool.instance(val >= iLconstReal.getVal());
        } else {
            throw new Error();
        }
    }


    @Override
    public boolean isEqualTo(ILconst other) {
        if (other instanceof ILconstInt iLconstInt) {
            return (val == iLconstInt.getVal());
        } else if (other instanceof ILconstReal iLconstReal) {
            return (val == iLconstReal.getVal());
        } else {
            return false;
        }
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        if (!super.equals(o)) return false;
        ILconstInt that = (ILconstInt) o;
        return val == that.val;
    }

    @Override
    public int hashCode() {
        return Objects.hash(val);
    }
}
